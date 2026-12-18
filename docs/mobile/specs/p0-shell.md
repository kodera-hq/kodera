# p0-shell: the You tab without test cards, and no hard-coded workspace

Status: Planned. Wave V1. Tickets 0.5 and 0.6. Security-relevant: security-angle review plus a third reviewer (Lead decision 3; README rule 8).

## 1. Problem

Findings: IA-01 (P0), IA-05, IA-21, SI-06, ONB-01, ONB-13, VIS-16, MSG-30, AND-04.

What a member sees today, on both platforms:

- The third tab (iOS *Profil*, `SignedInView.swift:178-205`; Android `WorkspaceTab.PROFILE`, `SignedInScreen.kt:260-308`) shows a title, the member card, then seven cards: `CommunityWorkspaceCard`, `VoiceCallDockCard`, `PasskeyDeviceBindingCard`, `DocsWorkspaceCard`, `SoundPreferencesCard`, `ChannelPollCard` and `WorkspacePreferencesCard`. Most of their buttons are disabled, and their text reads like an engineering log ("No live voice transport is configured in this build…"). Sign out is at the very bottom, several screens down. On Android the tab also repeats the `Kodera` wordmark above the title (`SessionHeader()`, `:261`, `:341-348`); iOS shows the title only (`:182`).
- `CommunityWorkspaceCard` shows a **second channel list**. It is hard-coded in `CommunityWorkspaceBlueprint` (iOS `packages/KoderaDomain/Sources/KoderaDomain/CommunityStructure.swift`; Android `domain/src/main/kotlin/io/kodera/android/domain/CommunityStructure.kt`). It lists 15 channels, including the internal channels `dev`, `strategy`, `ops-oncall` and `kodera-git-tracker` and the partner channels `partner-onboarding` and `partner-feedback`. **Every organisation sees it**, customers included. Its channels do not open, and each one has an Invite button.
- The real channel list also uses that blueprint:
  - iOS `SignedInView.swift:371-392` matches each category by id or name and adds an audience subtitle and a "Federated partner" badge. `:410` builds an invite scope for every active channel.
  - Android `SignedInScreen.kt:636` and `:695` **decide whether a channel shows Invite by comparing the channel name** with the blueprint's `PRIVATE_INTERNAL` list (`canInvite`, `:640`, `:699`). `:651-690` add "private internal", "federated" and partner badges the same way.
- Invite links are built by `CommunityCategoryPresentation.makeInviteScope` (iOS `CommunityWorkspaceCard.swift:35-50`; Android `CommunityWorkspaceCard.kt`). Both platforms default the server name to `community.kodera.io` (the blueprint's `canonicalDomain` / `CANONICAL_DOMAIN`) for every organisation, so a customer's invite link points at the Community server.
- Both app READMEs still describe the blueprint as a feature (`apps/ios/README.md:57`, `apps/android/README.md:55`).

## 2. Required behaviour (iOS and Android)

### 2.1 You tab, Release builds

R1. From top to bottom, the tab shows: the title (existing key `session.title`, whose text p0-copy rewrites later), the member card in all its current states (loading, loaded, Kodera unavailable, no organisation yet, each with its current actions), and the Sign out button with its hint. Release builds show nothing else. On Android the `brand_name` wordmark leaves this tab, so both platforms show the same header.

R2. Sign out is entirely visible without scrolling, at default text size, in a 393 × 852 pt (iOS) or dp (Android) viewport, in dark and light mode.

R3. Sign out behaviour, its hint and the `PINNED_COPY` pin stay unchanged.

### 2.2 Developer diagnostics, DEBUG builds only

R4. In DEBUG builds, one more row sits below Sign out: "Developer diagnostics" (`diagnostics.open`). It opens a full screen titled "Developer diagnostics", with a back control, that shows six cards in this order: `VoiceCallDockCard`, `PasskeyDeviceBindingCard`, `DocsWorkspaceCard`, `SoundPreferencesCard`, `ChannelPollCard`, `WorkspacePreferencesCard`. Cards, scopes and sessions are unchanged: what a card received in the Profile tab, it receives here.

R5. `ChannelInviteSheet` stays in the code, DEBUG-only (Lead answer 1), and **nothing opens it in Phase 0**: no channel row and no diagnostics row. A DEBUG entry would need the tenant server name, which today only the session's private Matrix session holds (`AppSessionModel.activeMatrixSession`, `SessionController.activeMatrixSession`). Exposing it would touch session files that p0-entry owns in this wave, and B14 replaces the sheet anyway (section 8).

R6. System back (Android) and the back control (iOS) leave diagnostics and return to the You tab. On Android, diagnostics is a state of `WorkspaceNavigationState` (for example `diagnosticsOpen`), so `canGoBack` and `back` handle it with the existing `BackHandler`. Back from the You tab still returns to Channels.

R7. **Release binaries contain no code that reaches these cards.**
- iOS: wrap the whole content of each card file, and of `ChannelInviteSheet.swift`, in `#if DEBUG` … `#endif`. Nothing else in those files changes. `DeveloperDiagnosticsView.swift` is new and also wrapped entirely. The scope builders in `SignedInView.swift` (`voiceScope`, `docsScope`, `soundScope`, `pollScope`, `preferencesScope`) move under `#if DEBUG`.
- Android:
  - The card composables move, unchanged apart from package and imports, to `app/src/debug/kotlin/io/kodera/android/diagnostics/`.
  - A same-named `DeveloperDiagnostics` object is declared in both `app/src/debug/…/diagnostics/` and `app/src/release/…/diagnostics/`, like `DevelopmentBuild.kt` does today. The release object renders nothing.
  - Types that main code needs stay in `app/src/main`, in the `io.kodera.android.session` package, so `SessionController.kt` and `MainActivity.kt` need no change. `PasskeySessionCoordinator` moves to its own file. The invite types (`ChannelInviteError` to `ChannelInviteCoordinator`, `ChannelInviteSheet.kt:47-298`) move to `session/ChannelInviteCoordinator.kt`. Only the `ChannelInviteSheet` composable moves to `src/debug`.
  - `SignedInScreen` keeps its parameter list (`inviteCoordinator`, `passkeyCoordinator` …), so the call in `MainActivity.kt:84-109` stays as it is.
  - Main code never branches on `BuildConfig.DEBUG` for this.

### 2.3 Hard-coded workspace removed (Lead decision 3)

R8. `CommunityWorkspaceCard` is **deleted**, not moved to diagnostics: `App/CommunityWorkspaceCard.swift` and `session/CommunityWorkspaceCard.kt`.

R9. `CommunityWorkspaceBlueprint` and every type that exists only for it are deleted from both domain packages, with their tests. After this lane, **no shipped source** contains a string literal equal to an internal channel name (`dev`, `strategy`, `ops-oncall`, `kodera-git-tracker`, `partner-onboarding`, `partner-feedback`), nor the text `Core Kodera`, `Design Partners` or `community.kodera.io`. Shipped sources are `apps/ios/App`, `apps/ios/packages/*/Sources`, `apps/android/app/src/main`, `apps/android/domain/src/main` and `apps/android/client/src/main`. Test fixtures in package test targets (for example `MatrixInvitationTests`) may keep these strings: they are not shipped. Lead decision 8 keeps the `community.*` catalogue entries until p0-copy; they hold descriptions, not channel names.

R10. In the real channel list, a category header shows the server's `name` and nothing else: no audience subtitle and no "federated", "private internal" or partner badge. No visual choice may depend on a channel or category name.

R11. **No Invite button on any channel row, in any build.** See section 8.

R12. The README paragraph on the community structure (`apps/ios/README.md:57`, `apps/android/README.md:55`) is rewritten to say what remains: the invitation parsers and the DEBUG-only invite sheet, and that the hard-coded Community structure was removed (AGENTS.md rule 7).

## 3. Out of scope

- The You tab as a grouped settings list, with Appearance, Help and Version (Phase 2), and the theme picker (Phase 2, D3).
- Any change to the text of an existing key, including `session.title` and the tab label (p0-copy, wave V4).
- Blocking states and the Proximity tab (p0-blocking, wave V3). Channel row density (Phase 2).
- Any invite flow (B14, Phase 2; section 8).
- The `ChannelInviteCoordinator` package and client code, other than the Android file split in R7.
- Package test fixtures that mention the internal names (R9).

## 4. Files allowed

| iOS (`apps/ios/`) | Android (`apps/android/`) |
|---|---|
| `App/SignedInView.swift` | `app/src/main/kotlin/io/kodera/android/session/SignedInScreen.kt` |
| `App/CommunityWorkspaceCard.swift` (delete) | `…/session/CommunityWorkspaceCard.kt` (delete) |
| `App/DeveloperDiagnosticsView.swift` (new) | `app/src/{debug,release}/kotlin/io/kodera/android/diagnostics/DeveloperDiagnostics.kt` (new) |
| `App/{VoiceCallDockCard,PasskeyDeviceBindingCard,DocsWorkspaceCard,SoundPreferencesCard,ChannelPollCard,WorkspacePreferencesCard,ChannelInviteSheet}.swift` (DEBUG wrap only) | the same seven files under `…/session/`, moved to `app/src/debug/kotlin/io/kodera/android/diagnostics/`; new `…/session/PasskeySessionCoordinator.kt` and `…/session/ChannelInviteCoordinator.kt` |
| `packages/KoderaDomain/Sources/KoderaDomain/CommunityStructure.swift` (delete) | `domain/src/main/kotlin/io/kodera/android/domain/CommunityStructure.kt` (delete) |
| `packages/KoderaDomain/Tests/KoderaDomainTests/CommunityStructureTests.swift` (delete) | `domain/src/test/kotlin/io/kodera/android/domain/CommunityStructureTests.kt` (delete) |
| `AppTests/Wave5ParitySurfaceTests.swift` (drop `testCommunityWorkspacePresentationCoversThreeCanonicalCategoriesAndInviteScopes`) | `app/src/test/kotlin/io/kodera/android/session/Wave5ParitySessionTests.kt`; moved cases go to `app/src/testDebug/` |
| | `…/session/WorkspaceNavigationState.kt` and `app/src/test/…/session/WorkspaceNavigationStateTests.kt` (the diagnostics state, R6) |
| `README.md` (the paragraph at `:57`, R12) | `README.md` (the paragraph at `:55`, R12) |
| `App/Resources/Localizable.xcstrings` (add `diagnostics.*` only) | `app/src/main/res/values/strings.xml`, `values-en/strings.xml` (add `diagnostics_*` only) |

Not touched: `AppSessionModel.swift`, `SessionController.kt`, `MainActivity.kt` (p0-entry owns them in V1). Later waves: `SignedInView.swift`, `SignedInScreen.kt` and `WorkspaceNavigationState.kt` go to p0-blocking (V3), then p0-copy (V4).

## 5. Strings

These are used from DEBUG code only. They still follow the product voice.

| Key (iOS) | French | English |
|---|---|---|
| `diagnostics.open` | Diagnostics développeur | Developer diagnostics |
| `diagnostics.title` | Diagnostics développeur | Developer diagnostics |
| `diagnostics.notice` | Visible uniquement dans les versions de développement. | Only shown in development builds. |
| `diagnostics.back` | Retour | Back |

## 6. Acceptance criteria

1. The Release configuration builds on both platforms (CI "Unsigned release-configuration simulator build"; `:app:assembleRelease`).
2. A Release host or unit test shows that the You tab's sections are exactly {title, member, sign out}. iOS uses a pure function such as `ProfileLayout.sections(isDebug:)`. Android uses `DeveloperDiagnostics.available == false` in `src/testRelease`.
3. A Debug test shows the diagnostics row and the six cards, in the order of R4. No test or code path opens `ChannelInviteSheet`.
4. This command prints nothing, run from `apps/` on the lane's head:
   `grep -rnE --include='*.swift' --include='*.kt' '"(dev|strategy|ops-oncall|kodera-git-tracker|partner-onboarding|partner-feedback)"|Core Kodera|Design Partners|community\.kodera\.io' ios/App ios/packages/*/Sources android/app/src/main android/domain/src/main android/client/src/main`
   On `main` at `3ee3c65f` it finds 31 lines, all in the files this lane deletes.
5. No source under `app/src/main` (Android) or outside a `#if DEBUG` region (iOS) refers to any of the seven card or sheet symbols.
6. No channel row in any build has an Invite control. The category header shows the server name only.
7. Android: with diagnostics open, system back returns to the You tab, and a second back returns to Channels (`WorkspaceNavigationStateTests`).
8. Visual proof, simulator and emulator captures (README rule 7):
   - `p0-shell-<platform>-you-{dark,light,large}.png` in a Release-configuration build; Sign out is visible in the dark and light captures;
   - `p0-shell-<platform>-channels-{dark,light}.png`, with no badge and no Invite;
   - `p0-shell-<platform>-diagnostics-dark.png` in a Debug build.
9. The existing tests pass after the changes listed in section 7.

## 7. Tests to add

- iOS (`KoderaAppTests`):
  - `ProfileLayoutTests` (new file): Release and Debug sections.
  - A test that the category presentation of a snapshot whose names include `strategy` or `Core Kodera` adds nothing: no subtitle and no badge.
  - The Wave5 community case is removed together with the blueprint.
- Android:
  - `src/testRelease/…/DeveloperDiagnosticsReleaseTests.kt` (diagnostics absent).
  - `src/testDebug/…/DeveloperDiagnosticsDebugTests.kt` (order of the entries).
  - A JVM test of the channel-row model: no Invite and no badge, whatever the names.
  - `WorkspaceNavigationStateTests`: the diagnostics back cases of criterion 7.
  - The Wave5 cases that use moved symbols move to `src/testDebug`.

## 8. Security notes (Lead decision 3)

**Visibility and the right to invite come from server data, never from comparing names.** This lane removes every decision taken from a channel or category name.

What Core exposes today, checked in `packages/api-contract/core-api.openapi.yaml` and `apps/server`:

- `getWorkspace` (`GET /organisations/{organisation_id}/workspace`, contract `:1726-1760`) is **filtered server-side by channel policy**: "A channel is returned only when the caller's current membership may view it under its resolved resource policy … A channel the caller may not view is absent, never redacted." The server builds that view in `apps/server/apps/workspaces/structure.py` (`_visible_structure`, `:200`, with its `may_view` check). So whether a member may see a channel is already answered by the channel being in the payload. The app shows exactly what it receives and adds nothing.
- The channel object (`WorkspaceChannel`, contract `:20794`; serialised by `apps/server/apps/workspaces/api/serializers.py:16-26`) has exactly `id`, `kind`, `name`, `template_key`, `topic`, `lifecycle`, `room_state` and `is_confidential`. **No per-channel field says whether a channel is private or public, and none says whether the caller may invite.**
- The workspace object carries `allow_member_invites` (contract `Workspace`, `:20636`; serializer `:37`). It is one workspace-wide setting, not a per-channel right of the caller, and no operation lets a member act on it: `createWorkspaceInviteLink` (`POST /organisations/{organisation_id}/workspace/invite-links`, `:6849`) is limited to `org_owner` and `org_admin`. Both apps parse the field and ignore it, and this lane keeps ignoring it.
- The workspace role permissions are `channel.view`, `message.post`, `media.connect` and `media.speak` (contract `:17829`); none is an invite right. The per-channel access document (`getChannelAccess`, `:2320`) is for `org_owner` and `org_admin` only.
- `is_confidential` describes message handling. It is not an audience or invite signal, and must not be used to show or hide Invite.

**Fallback.** The per-channel right does not exist, so: **no Invite in any build's channel list**, and `ChannelInviteSheet` is DEBUG-only with no entry point (R5).

**Where Invite comes back (Lead answer 2).** The invite contract belongs to **B14** (invitation, Phase 2); no separate ticket is opened. That contract must expose **both**:
- a per-channel `can_invite` for the caller, computed by the server; **and**
- a share link issued by the server. The app never builds a link itself, and never on `community.kodera.io` or any other constant.

Until B14 ships both, Release builds have no Invite button anywhere.

**B14 update (supersedes the interim fallback on lines 137 and 143 above).** Core `0.76.0` now emits per-channel and workspace `can_invite` capabilities on workspace payloads. The Release `InviteSheet` reads live `can_invite` from the active snapshot and enforces zero-URL-fabrication: it renders `ShareLink` and a QR code only when Core returns a valid HTTPS `share_url`, and otherwise shows the opaque code explicitly labelled as an invitation code with local-only clipboard copy alongside email invitations.

Other notes:

- The Community structure, the internal names and `community.kodera.io` as a default server name leave the binary with the code (R9). The `community.*` descriptions stay in the catalogue until p0-copy deletes them (decision 8). They contain no channel name.
- DEBUG builds are not meant for distribution: TestFlight archives and the Play internal bundle (`:app:bundleRelease`) use the Release configuration. The lane confirms this in the release scripts before merging.
- Review: the security angle, plus a third reviewer (decision 3).
