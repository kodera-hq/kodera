# p0-blocking: full-screen blocking states, a stable shell, and Around me without per-person actions

Status: Planned. Wave V3. Tickets 0.9 and 0.11. Security-relevant: session and member states, so it gets the security-angle review and the dedicated security audit (README rule 8). It also owns the final G0 Android back UI test (Lead answer 5).

## 1. Problem

Findings: IA-03 (P0), AND-14, IA-08, AND-19, COV-10.

**0.9: what a member sees today.**
- iOS: the shell (`TabView`) shows from the moment the member is signed in. While `/me` is loading, or when it fails or answers "no organisation yet" (403), the default Channels tab shows an **empty card, with no message and no spinner**. `OrganisationChannelsLoader` sets `workspace = .hidden` (`packages/KoderaClient/Sources/KoderaClient/OrganisationChannelsLoader.swift:174`) and `member = .loading` (`:179`), and `workspaceStatusKey` maps `.hidden` to nothing (`App/SignedInView.swift:312-314`). The explanation and its "Try again" / "Check again" buttons exist only on the Profile tab (`memberCard`, `SignedInView.swift:246-310`).
- Android: until `/me` answers, the screen is a column with no tab bar, holding the header, the member card and Sign out (`session/SignedInScreen.kt:197-201`). The tab bar appears when the answer arrives, and the layout jumps (AND-14). Going to the background calls `invalidateRead`, which sets the workspace to `Hidden` (`SessionController`, the background path). On return the screen drops back to that column until `/me` answers again.
- Both: a workspace that is not initialised, or whose setup is pending or failed, shows only a line of text inside the channel card.

**0.11: what a member sees today on the Proximity tab.**
- Android shows the voluntary check-in screen **and** the old `ProximityCheckInCard` below it (`SignedInScreen.kt:252`), with "Safe", "Need help" and "Muster point" buttons and radio jargon (AND-19). iOS still carries the same old card, `App/ProximityCheckInCard.swift`, as dead code that nothing references.
- Each detected person has two buttons, "#proximity room" and "Voice channel" (iOS `App/Proximity/ProximityVoluntaryCheckInView.swift:380-416`; Android `proximity/ProximityVoluntaryCheckInScreen.kt:507-535`). They suggest a private exchange or a call with **that person**. In fact the `peer` argument is ignored (`AppSessionModel.openProximityThread(for:)` / `startProximityCall(for:)`, `:579-588`; `SessionController.openProximityThread` / `startProximityCall`, `:738-754`).
- When no channel is named `proximity`, `proximityTextChannel` falls back to **the first text channel** (`AppSessionModel.swift:566-571`; `SessionController.kt:732-735`). "Voice channel" opens the first audio channel.

## 2. Required behaviour (iOS and Android)

### 2.1 Blocking states (0.9)

R1. Between sign-in and the first usable workspace, the app shows **one full-screen blocking view**, with no tab bar, on both platforms. The shell with its tabs appears **once**, when the member is loaded and the workspace answer is loaded and usable. Android stops showing the column with no tabs. iOS stops showing tabs over an empty list.

R2. The blocking view has a monogram tile, a title, an optional body, its actions, and **Sign out**. Sign out is part of every state, the first 400 ms included, and is always visible without scrolling; the *Actions* column below lists only what comes **in addition** to it. Its states:

| State (iOS `member` / `workspace`; Android `MemberState` / `WorkspaceViewState`) | Title | Body | Actions |
|---|---|---|---|
| member loading, under 400 ms | none (tile only) | none | none |
| member loading, 400 ms to 5 s | `shell.blocked.loading` | none | spinner, silent to assistive tech |
| member loading, 5 s or more | `shell.blocked.loading` | `shell.blocked.slow` | Try again (`session.retry`) |
| `coreUnavailable` | `shell.blocked.unavailable_title` | `shell.blocked.unavailable_body` | Try again |
| `noOrganisationYet` (403) | `shell.blocked.no_workspace_title` | `shell.blocked.no_workspace_body` | Check again (`session.check_again`) |
| member loaded, workspace loading | as "member loading", with the same timers | | |
| workspace loaded, `state == not_initialised`, or `setup.state` `pending` / `running` | `shell.blocked.not_ready_title` | `shell.blocked.not_ready_body` | Check again |
| workspace loaded, `setup.state == failed` | `shell.blocked.failed_title` | `shell.blocked.failed_body` | Check again |
| workspace `unavailable` with `forbidden` or `notFound` | `shell.blocked.no_workspace_title` | `shell.blocked.no_workspace_body` | Check again |
| workspace `unavailable` with any other failure, or `targetUnavailable` | `shell.blocked.unavailable_title` | `shell.blocked.unavailable_body` | Try again |

R3. Each state change announces the title once (VoiceOver announcement; TalkBack live region). Focus moves to the title on a terminal state, and never while the state is merely loading.

R4. **The shell stays stable once shown.** A re-read in the background, on returning to the foreground or on retry keeps the shell and its last data on screen. The app goes back to the blocking view only on a *terminal* answer: `noOrganisationYet`, workspace `forbidden` or `notFound`, or `not_initialised`. Android's foreground re-read must not flash the blocking view.
- On a transient failure after the shell was shown, the Channels tab shows an error row with Try again, inside the tab, as today's `workspace.*` messages do.
- **What is retained is display-only.** The shell keeps a separate presentation snapshot of the last loaded workspace (names and order of the channels and categories it shows). The snapshot grants nothing. The authoritative workspace state, the `Loaded` state that authorises opening a channel and the proximity scope (Android `SessionController.kt:720-764`, `:1019-1144`; iOS `AppSessionModel.swift:166-190`), is still invalidated at the start of every re-read: it leaves `Loaded` until the server answers again. Until the re-read answers, opening a channel or starting a proximity action from the snapshot is refused (the row shows the in-tab loading or error state), never served from the snapshot.

R5. Returning to the foreground while blocked on `noOrganisationYet` checks again, as today (`SessionController.kt:445`; the iOS `body` comment at `SignedInView.swift:285-288`).

R6. Sign out from the blocking view behaves exactly like Sign out from You: same method, same hint.

### 2.2 Around me cleanup (0.11)

R7. Android: delete `ProximityCheckInCard.kt` and its call in `SignedInScreen.kt`. `ProximityV2CheckInController` stays, because tests still reference it. iOS: delete the dead `App/ProximityCheckInCard.swift`.

R8. Remove the two per-person buttons from every detected person's row, on both platforms. Remove the `onOpenEphemeralThread` / `onStartDirectCall` parameters, `openProximityThread(for:)` / `startProximityCall(for:)`, and `proximityAudioChannel`.

R9. Add **one** row, outside the people list: "Open #proximity" (existing key `proximity.voluntary_open_thread`, whose text p0-copy changes). It opens the channel named `proximity`, matched case-insensitively against the server-filtered workspace list. **No fallback:** with no such channel, the row is absent. This name match only finds which channel to open, among channels the server already lets the member see. It grants nothing. See section 8.

R10. Nothing else on the Around me screen changes in this lane: radar copy, badges and the consent flow stay.

### 2.3 The G0 back test (Lead answer 5)

R11. This lane owns the final Android UI test of the G0 criterion "system back from a conversation returns to the channel list". It runs on the **production** `SignedInScreen`, with the blocking states of this lane in place, using the harness and the back witness from p0-testinfra (Robolectric, `createComposeRule`). If composing `SignedInScreen` needs a test seam, the seam is part of this lane's `SignedInScreen.kt` change.

## 3. Out of scope

- Skeleton rows, pull-to-refresh, and the channel list redesign (Phase 2).
- Around me as a pushed screen from Channels, and its new copy (Phase 2, p0-copy).
- Changing the text of existing keys (p0-copy).
- The launch and restore screen before sign-in (ONB-09). This lane starts after sign-in.

## 4. Files allowed

| iOS (`apps/ios/`) | Android (`apps/android/`) |
|---|---|
| `App/SignedInView.swift` | `app/src/main/kotlin/io/kodera/android/session/SignedInScreen.kt` |
| `App/BlockingStateView.swift` (new) | `…/session/BlockingStateScreen.kt` (new) |
| `App/AppSessionModel.swift` (the shell-visibility state, the proximity members in R8 and R9) | `…/session/SessionController.kt` (the same, and the foreground re-read in R4) |
| `packages/KoderaClient/Sources/KoderaClient/OrganisationChannelsLoader.swift` (only if R4's presentation snapshot needs a read-only copy of the last workspace; the authoritative state is still invalidated on every re-read) | `…/session/WorkspaceNavigationState.kt` |
| `App/Proximity/ProximityVoluntaryCheckInView.swift` | `app/src/main/kotlin/io/kodera/android/proximity/ProximityVoluntaryCheckInScreen.kt` |
| `App/ProximityCheckInCard.swift` (delete) | `…/session/ProximityCheckInCard.kt` (delete) |
| `AppTests/ProximityVoluntaryCheckInTests.swift`, `AppTests/AppSessionModelTests.swift` (`testProximityActionsOpenNamedTextThenFallbackAndFirstActiveAudio` is rewritten without the fallback) | `app/src/test/…/proximity/*`, `…/session/SessionControllerTests.kt`, `…/session/MemberStateTests.kt` |
| `scripts/ci/validate-app-session-results.py` (if a listed test changes) | `app/src/main/kotlin/io/kodera/android/MainActivity.kt` (the proximity wiring: `:82-83`, `:105-108`) |
| `packages/KoderaClient/Tests/KoderaClientTests/OrganisationChannelsLoaderTests.swift` (only with the loader change) | `app/src/test/…/session/SignedInScreenBackTests.kt` (new, R11) |
| `App/Resources/Localizable.xcstrings` (add `shell.blocked.*` only) | `app/src/main/res/values/strings.xml`, `values-en/strings.xml` (add `shell_blocked_*` only) |

This lane runs alone in wave V3, so no other lane edits these files at the same time. Earlier owners: p0-shell (V1) for the shell files and `WorkspaceNavigationState.kt`; p0-entry (V1) and p0-conv (V2) for the session files; p0-theme (V2) for `MainActivity.kt`. p0-copy (V4) comes next.

## 5. Strings

| Key (iOS) | French | English |
|---|---|---|
| `shell.blocked.loading` | Chargement de votre espace… | Loading your workspace… |
| `shell.blocked.slow` | C’est plus long que d’habitude. Vous pouvez réessayer ou vous déconnecter. | This is taking longer than usual. You can try again or sign out. |
| `shell.blocked.unavailable_title` | Kodera ne répond pas | Kodera isn’t responding |
| `shell.blocked.unavailable_body` | Votre session reste active. Réessayez dans un instant. | You’re still signed in. Try again in a moment. |
| `shell.blocked.no_workspace_title` | Pas encore d’espace | No workspace yet |
| `shell.blocked.no_workspace_body` | Votre compte n’a encore accès à aucun espace. Si vous êtes en train d’en créer un, terminez sur le web, puis vérifiez à nouveau. | Your account doesn’t have access to a workspace yet. If you’re setting one up, finish on the web, then check again. |
| `shell.blocked.not_ready_title` | Votre espace se prépare | Your workspace is being set up |
| `shell.blocked.not_ready_body` | Cela peut prendre quelques minutes. Vérifiez à nouveau dans un instant. | This can take a few minutes. Check again in a moment. |
| `shell.blocked.failed_title` | Votre espace n’est pas prêt | Your workspace isn’t ready |
| `shell.blocked.failed_body` | Sa préparation s’est arrêtée. L’équipe Kodera doit intervenir : écrivez à support@kodera.io. | Its setup stopped. The Kodera team needs to step in: write to support@kodera.io. |

Existing keys used without change: `session.retry`, `session.check_again`, `session.sign_out`, `session.sign_out_hint`, and `proximity.voluntary_open_thread`.

## 6. Acceptance criteria

1. iOS and Android show the same blocking view for each state in R2. A pure presentation function from (member, workspace, elapsed time) to the view state is tested on each platform.
2. No tab bar is visible in any blocking state. Exactly one transition goes from blocking to shell. No layout jump happens inside the shell.
3. Background, then foreground, with a loaded shell: the shell stays (Android test of the foreground re-read). During that re-read the authoritative workspace state is not `Loaded`, and opening a channel from the snapshot is refused until the re-read answers (tested on both platforms).
4. A 403 after the shell was shown switches to the "no workspace" blocking view.
5. Sign out is visible without scrolling in every blocking state, including the first 400 ms, at default and large text, on a 393 × 852 viewport. The presentation function of criterion 1 returns Sign out for every state.
6. No per-person action exists in Around me. With no `proximity` channel there is no "Open #proximity" row, and no other channel opens.
7. Android: `ProximityCheckInCard` and its strings are no longer referenced. Its keys become dead, and p0-copy deletes them.
8. **Snapshots are required (from wave V2 on)**, for each blocking state in dark, light and large, with the same names on both platforms (`p0-blocking-<platform>-<state>-<variant>`), plus Around me with two people detected. Simulator captures of the same are attached to the pull request.
9. **G0 back test (R11).** On Android, a Robolectric UI test composes the production `SignedInScreen` with a loaded member and workspace, opens a conversation, sends system back through `onBackPressedDispatcher.onBackPressed()`, and asserts that the channel list is shown, the conversation is closed and the activity is still alive. A second back from Channels leaves the app, as today. The test is green in CI and named in the pull request as the G0 evidence.

## 7. Tests to add

- iOS:
  - `BlockingStatePresentationTests` (every row of R2, the 400 ms and 5 s timers with an injected clock);
  - `AppSessionModelTests` for R4 and for R9 without fallback;
  - `ProximityVoluntaryCheckInTests` without the per-person actions;
  - snapshots via p0-testinfra.
- Android:
  - a JVM test of the same presentation function;
  - `SessionControllerTests` for the foreground re-read and the 403 after the shell;
  - Around me tests without the per-person callbacks;
  - Roborazzi snapshots;
  - `SignedInScreenBackTests` (new): the G0 back test of criterion 9.

## 8. Security notes

- The blocking view must reveal no organisation, workspace or channel data it did not already have. For `noOrganisationYet` and a 403 it shows nothing from a previous session.
- R4 keeps stale data on screen only for the **same** signed-in session and organisation, and only as a display-only presentation snapshot: it never authorises opening a channel or a proximity action, so a member removed meanwhile cannot act on stale authority. A session or organisation change clears the shell before anything renders. A terminal authorisation answer (403, `forbidden`, `notFound`) removes the shell at once. The app never keeps showing channels the server has stopped returning.
- R9 matches a channel name only to choose which visible channel to open. It never decides visibility or permissions, in line with Lead decision 3. The list it searches is the server-filtered `getWorkspace` answer. Removing the first-text-channel fallback stops the app opening an unrelated channel under a "#proximity" label.
