# p0-entry: one sign-in indicator, Cancel, one notice, field above the keyboard

Status: Planned. Wave V1. Ticket 0.10. Security-relevant: it touches the sign-in return, the tokens and the session, so it gets the security-angle review and the dedicated security audit (README rule 8).

## 1. Problem

Findings: RT-03, RT-05, ONB-05, AND-05, AND-06, AND-07.

What a member sees today on the entry screen (`App/OrganisationEntryView.swift`; Android `entry/OrganisationEntryScreen.kt`).

**Several indicators at once.**
- iOS: the Community button shows a spinner and "Connecting…" (`:210-216`). The bottom of the screen also shows a second spinner, "Signing in…" (`sessionNotice`, `:451-470`).
- Android: the busy label in the button (`:279`, `:290`), a "Connecting…" caption (`:293-296`), and a third row with a spinner, "Signing in…" and Cancel (`:304-316`).

**No Cancel on iOS.** `AppSessionModel.signIn` (`App/AppSessionModel.swift:285-334`) has no cancel path. `AppAuthBackend.present` (`packages/KoderaAuth/Sources/KoderaAuth/AppAuthBackend.swift:121-147`) waits on a continuation. Only a 600-second watchdog ever cancels the browser flow. The Community lookup has its own `cancelQuickEntry()` (`App/OrganisationEntryModel.swift:240`), which nothing on screen calls during sign-in.

**Android Cancel has a gap after the last check.** `SessionController.cancelSignIn` (`:330-333`) calls the backend's `cancelAuthorization`, and the backend honours it at every step: the claim is taken before discovery (`auth/AppAuthBackend.kt:121`), and `browser.ensureLive(claim)` runs after discovery, after the browser step and again after the code exchange (`:136`, `:147`, `:161`, `:176`). But:
- the grant is stored afterwards, by `KoderaSignInService.signInAccepted` (`client/KoderaSignInService.kt:113-148`, `persist(grant)` at `:134`), with no cancel check. A Cancel that lands between the last `ensureLive` and `persist` is lost, and the member ends signed in;
- the controller's completion check is phase-only (`SessionController.kt:418-419`: `closed || phase != SigningIn`). It cannot tell one attempt from the next;
- the Community lookup (`OrganisationEntryViewModel.startCommunityAccess`, `:86-107`) runs before `signIn`, so `cancelSignIn` does not reach it.

**Contradictory notices.** Android clears `notice` only in `SessionController.signIn` (`:404`). The Community path first runs the lookup, so "Sign-in cancelled." stays on screen during the new "Connecting…" (AND-05). Errors appear in two styles in two places: a red container (`quickEntryError`, `:297-303`) and neutral text inside the expandable search (`:162-168`). The offline message can show twice (AND-06).

**Field under the keyboard.**
- iOS: the organisation field (`:283-302`) is in a `ScrollView` (`:60`) with no `ScrollViewReader`. When the keyboard opens, nothing scrolls to the field (RT-03).
- Android: expanding "Join another workspace" (`AnimatedVisibility`, `:147`) neither focuses the field nor scrolls, and the Search button stays under the keyboard (AND-07).

## 2. Required behaviour (iOS and Android)

R1. **One indicator.** From the tap that starts an attempt to its end, the screen shows exactly one progress indicator: inside the button that started the attempt. An attempt is the Community lookup, then the browser step, then the code exchange, then storing the session. The button's label is "Signing in…" (existing key `signin.in_progress` / `signin_in_progress`). No separate caption and no bottom spinner. The other start buttons are disabled while it runs.

R2. **Cancel, on both platforms, at every step.** While an attempt runs, a secondary "Cancel sign-in" button sits directly under the busy button. What it does depends on how far the attempt got:
- **The Community lookup is still running** (the controller has not called `signIn` yet). Cancel stops the lookup: iOS `cancelQuickEntry()`; Android `cancelCommunityAccess()` (`OrganisationEntryViewModel.kt:118-121`), which fences `quickTicket`. Android `cancelLookup()` (`:122-125`) stops only a manual search; it does not reach the Community lookup and must not be used for it. The attempt never reached the service, so the screen returns at once to the signed-out entry screen with the neutral notice "Sign-in cancelled." (existing `signin.cancelled`).
- **The controller has called `signIn` for its ticket** (R4), whatever the step: wiping a leftover session, waiting for an earlier revocation, discovery, the browser step, the code exchange or storing. Cancel calls the service's `cancelSignIn(ticket)` (R3). Until the answer arrives, the busy button stays and Cancel is disabled. Then:
  - `true`: the controller invalidates the ticket, and the screen returns to the signed-out entry screen with "Sign-in cancelled.". The service guarantees that this attempt stores nothing and that its browser step never opens, or is closed (R3).
  - `false`: the attempt had already stored its grant. The ticket stays current, no notice is shown, and the screen follows the attempt's signed-in completion.

The ticket is invalidated only in these two cases: `cancelSignIn` returned `true`, or the attempt never reached the service. The start buttons stay disabled, not hidden, until the cancelled attempt has fully returned, so a new attempt never meets the service's `inProgress` refusal. On both platforms that refusal today leaves the screen without a notice.

Android: like every service method (`SignIn.kt:101`, "call it off the main thread"), `cancelSignIn` runs on the controller's `workers` executor, never on the main thread, because it takes the service lock, which `signInAccepted` holds across the store write. The controller applies its answer on the main thread, only if the ticket is still the one it cancelled.

R3. **Service attempt keyed by the controller's ticket, with a pre-storage fence, identical on both platforms.**
- **The attempt type.** A new opaque type `SignInAttempt` is compared by identity: iOS, a `public final class SignInAttempt: Sendable` in `SignInService.swift`; Android, a `class SignInAttempt` in `client/SignIn.kt`. It carries no data. The controller creates one per attempt; it is the controller's ticket (R4).
- **The service API.** `SignInService` gains `signIn(issuer:prompt:attempt:)` (Android `signInAccepted(issuer, prompt, attempt)`) and `cancelSignIn(_ attempt:) -> Bool` (Android `cancelSignIn(attempt): Boolean`). The controller uses only these during sign-in. The existing methods stay, for restore and for the other callers.
- **What `cancelSignIn(attempt)` does**, atomically with the store write (Android under `lock`; iOS on the actor):
  - `attempt` is running and has stored nothing: the service marks it cancelled, asks the backend to stop it (`cancelAuthorization(attempt)`, below), and returns `true`;
  - `attempt` already stored its grant: it returns `false` and marks nothing. No new wipe path is added for this case;
  - `attempt` already ended without storing (a failure or an earlier cancel): it returns `true`, with nothing to do. To tell this case from the next one, the service remembers the last attempt that ended and whether it stored its grant (one slot);
  - `attempt` has not reached the service yet (Android: the worker is still in `ensurePreviousSessionWipedOnWorker()`; iOS: the `signInTask` has not reached the actor): the service **remembers** it as pre-cancelled, forwards the same pre-cancel to the backend, and returns `true`.
- **A remembered pre-cancel refuses the attempt when it starts.** `signIn(…, attempt:)` with the remembered attempt throws `cancelled` at once, before the `inProgress` check, before wiping a held session, before waiting for a revocation and before the backend is called. It writes nothing and clears the slot. One slot is enough: the controller never starts a new attempt before the cancelled one has returned (R2).
- **Cancel is sticky until the browser step.** After wiping a held session and waiting for a pending revocation (Android `wipeHeld()` and `awaitRevocation()`, up to 15 s; iOS `dropHeld()` and the revocation wait), the service reads the mark again, immediately before calling the backend, and throws `cancelled` if it is set. The backend's `authorize` also carries the attempt, and its new `cancelAuthorization(attempt)` either stops that attempt's claim or flow, or remembers the attempt (one slot) when it has not started yet. The backend refuses a cancelled attempt immediately before it opens the browser, atomically with the cancel:
  - Android: `BrowserStep.claim(attempt)` refuses an attempt already cancelled, under the step's `lock`, and the existing `ensureLive(claim)` checks (`AppAuthBackend.kt:136`, `:147`, `:161`, `:176`) keep stopping a claimed one;
  - iOS: `AppAuthBackend.present` checks the cancel on the main actor, in the same synchronous turn that calls `OIDAuthorizationService.present`, and the cancel entry point also runs on the main actor: it calls `flow.cancel` when a flow is open, and otherwise records the cancel. This covers OIDC discovery, which runs before `present` while `flow` is still `nil` (`AppAuthBackend.swift:50`, `:123-143`).
  The browser therefore never opens after `cancelSignIn` returned `true`.
- **The fence.** The service reads the mark **immediately before storing the grant, inside the same critical section as the store write**, and records "stored" in that same section: Android, under `lock` in `signInAccepted`, just before `persist(grant)`; iOS, in the actor, after `backend.authorize` returns and before `persist(grant)` in `authorizeAndKeep`, with no suspension point between the check and the write. A marked attempt throws `cancelled` and drops the grant. It does not revoke it, in line with the existing policy for refused and cancelled exchanges (`AppAuthBackend.kt:172-173`).
- **Fakes.** Every other `SignInService` and `AuthorizationBackend` implementation in the test trees gets the new methods through a protocol extension (iOS) or an interface default (Android), not an edit: `signIn(…, attempt:)` forwards to the existing `signIn`, `authorize(…, attempt)` forwards to the existing `authorize`, and `cancelSignIn` and `cancelAuthorization(attempt)` return `false` and mark nothing. On Android the existing no-argument `BrowserAuthorization.cancelAuthorization()` stays, for `onActivityCreated` (`SessionController.kt:340-343`).

R4. **Per-attempt completion, keyed by the same ticket.** Each attempt carries one `SignInAttempt` ticket, created by the controller when it calls `signIn`: Android, held by `SessionController`, replacing the phase-only check (`SessionController.kt:418-419`) with "this ticket is still current"; iOS, held by `AppSessionModel` next to the `AuthenticationContext` from `channels.beginAuthentication()`, which keeps its own role. The same ticket is passed to the service (R3). A completion is applied only if its ticket is still current. A completion from an invalidated or superseded ticket changes nothing on screen. A completion whose Cancel returned `false` keeps its ticket and is applied: the member ends signed in.

R5. **System back (Android).** While an attempt runs, system back does what Cancel does. Otherwise back keeps its current behaviour. iOS has no equivalent.

R6. **One notice.** The entry screen has one notice area, directly under the start buttons, showing at most one message. Errors use the error style (`badSoft` / `badInk`). "Cancelled" and "session ended" use the neutral style (`ink2`). The notice is **cleared when any new attempt starts**: Community, Create account, sign-in after a manual search, or a new manual search.

R7. **Search errors belong to the field.** The result of a manual search sits directly under the field and nowhere else: no match, invalid input, or "Kodera can't be reached". On Android this uses `supportingText` with `isError`. On iOS it is a text under the field, announced once. A network failure is shown once, in one place.

R8. **The field is never under the keyboard.**
- Opening "Join another workspace", or focusing the field, scrolls so that the field and its Search action sit above the keyboard. They stay there while typing. The keyboard's Search key submits.
- iOS: `ScrollViewReader` with `scrollTo(_:anchor:)` when focus changes.
- Android: on expand, `focusRequester.requestFocus()` plus a `BringIntoViewRequester` on the field and its button, inside the existing `imePadding`.

R9. **Accessibility.** The busy button announces "Signing in…" once. Cancel is reachable by VoiceOver and TalkBack, with a target of at least 44 pt / 48 dp and the hint `signin.cancel_hint`. The spinner itself stays silent, as today.

## 3. Out of scope

- The welcome screen redesign: single primary call to action, wordmark colour, "Create account" as a link, "Secure sign-in at kodera.io" (ONB-05, ONB-06, ONB-07, VIS-20). Planned for Phase 1 and Phase 2.
- "Join a workspace" as a pushed screen (ONB-14, Phase 2). Any change to existing copy (p0-copy).
- The first-launch storage notice (ONB-02). The behaviour of the system sign-in sheet itself. Identity-provider pages.
- Any change to PKCE, `state`, the issuer check, the redirect address or scheme, the browser choice, revocation, restore or sign-out.

## 4. Files allowed

| iOS (`apps/ios/`) | Android (`apps/android/`) |
|---|---|
| `App/OrganisationEntryView.swift` | `app/src/main/kotlin/io/kodera/android/entry/OrganisationEntryScreen.kt` |
| `App/OrganisationEntryModel.swift` | `…/entry/OrganisationEntryViewModel.kt`, `…/entry/OrganisationEntryState.kt` |
| `App/AppSessionModel.swift` (`cancelSignIn()`, the attempt ticket, `notice` clearing, near `signIn`) | `…/session/SessionController.kt` (`cancelSignIn`, the attempt ticket in `signIn`, `notice` clearing) |
| `packages/KoderaAuth/Sources/KoderaAuth/SignInService.swift` (`SignInAttempt`; protocol: `signIn(…, attempt:)`, `cancelSignIn`, their defaults) | `client/src/main/kotlin/io/kodera/android/client/SignIn.kt` (`SignInAttempt`; interface: `signInAccepted(…, attempt)`, `cancelSignIn`, their defaults) |
| `packages/KoderaAuth/Sources/KoderaAuth/KoderaSignInService.swift` (the R3 attempt, pre-cancel and fence) | `client/src/main/kotlin/io/kodera/android/client/KoderaSignInService.kt` (the R3 attempt, pre-cancel and fence) |
| `packages/KoderaAuth/Sources/KoderaAuth/{AuthorizationBackend,AppAuthBackend}.swift` (`authorize(…, attempt:)`, `cancelAuthorization(_:)`, reaching `flow.cancel`, the pre-browser check and the exchange) | `client/src/main/kotlin/io/kodera/android/client/AuthorizationBackend.kt` (`authorize(…, attempt)`, `cancelAuthorization(attempt)` and their defaults); `app/src/main/kotlin/io/kodera/android/auth/AppAuthBackend.kt` and `auth/BrowserStep.kt` (the attempt-keyed claim and cancel) |
| | `app/src/main/kotlin/io/kodera/android/MainActivity.kt` (the entry wiring, `:111-128`) |
| `packages/KoderaAuth/Tests/KoderaAuthTests/{KoderaSignInServiceTests,AppAuthBackendTests}.swift` and their fakes | `client/src/test/…/client/KoderaSignInServiceTests.kt` and its fake backend |
| `AppTests/AppSessionModelTests.swift` | `app/src/test/…/session/{SessionControllerTests,SignInBrowserTests}.kt`, `app/src/test/…/entry/OrganisationEntryViewModelTests.kt`, `app/src/test/…/auth/BrowserStepTests.kt` |
| `scripts/ci/validate-app-session-results.py` (if a listed test is renamed or added) | |
| `App/Resources/Localizable.xcstrings` (add `signin.cancel*` only) | `app/src/main/res/values/strings.xml`, `values-en/strings.xml` (add `signin_cancel_hint` only) |

`OrganisationEntryModel` tests go in a new file (`AppTests/OrganisationEntryModelTests.swift`), because `Wave5ParitySurfaceTests.swift` belongs to p0-shell in this wave. Any other `SignInService` or `AuthorizationBackend` fake in the test trees gets the new methods through the defaults of R3, not an edit. `AppAuthBackend.kt` is also changed by the Android verified App Link fix, which merges before this wave starts (README rule 3); this lane starts from `main` after it. Later waves: `AppSessionModel.swift`, `SessionController.kt` and `validate-app-session-results.py` go to p0-conv (V2) and p0-blocking (V3); `MainActivity.kt` to p0-theme (V2) and p0-blocking (V3).

## 5. Strings

| Key (iOS) | Android | French | English |
|---|---|---|---|
| `signin.cancel` (new on iOS) | `signin_cancel` (exists, unchanged) | Annuler la connexion | Cancel sign-in |
| `signin.cancel_hint` | `signin_cancel_hint` | Arrête la connexion en cours. Vous pourrez réessayer. | Stops signing in. You can try again. |

Existing keys used without change: `signin.in_progress`, `signin.cancelled`, the `discovery.*` messages. Once this lane stops using `welcome.community_connecting`, p0-copy deletes it as a dead key. No `entry.*` key is needed. The prefix stays reserved.

## 6. Acceptance criteria

1. During a Community sign-in, at every step, the screen shows one progress indicator and one Cancel. The Android test uses a fake backend that holds the browser step. iOS uses a hosted `OrganisationEntryModel` / `AppSessionModel` test with a held backend.
2. Cancel during the Community lookup, while a leftover session is wiped, while an earlier revocation is awaited, during OIDC discovery, during the browser step and during the code exchange each lead to signed-out with `signin.cancelled`. When Cancel comes before the browser step, the browser never opens: the fake presenter's open count stays 0, including when the Cancel arrives before the attempt reaches the service (pre-cancel). The cancelled attempt writes nothing.
3. **Fence test, both platforms** (`KoderaSignInServiceTests`): a fake backend returns a grant and, just before returning it, calls `cancelSignIn(attempt)` for the attempt it serves. The store's write count stays 0, the attempt fails `cancelled`, and `cancelSignIn` returned `true`. A second case calls `cancelSignIn(attempt)` after the attempt has stored its grant: it returns `false`, marks nothing, and the session is kept. A third case calls `cancelSignIn(attempt)` before `signIn(…, attempt:)`: it returns `true`, then `signIn` fails `cancelled` without calling the backend and without wiping or writing anything.
4. A completion from an invalidated ticket never changes the screen, even when a new attempt has started (R4). The ticket is invalidated only when `cancelSignIn` returned `true` or the attempt never reached the service. When `cancelSignIn` returned `false`, the screen follows the signed-in completion and never shows "Sign-in cancelled.".
5. After Cancel, the start buttons are disabled until the cancelled attempt returns; a new attempt then starts normally and never ends with no notice.
6. Starting any new attempt clears the previous notice: "Sign-in cancelled." is never visible together with "Signing in…".
7. A search with no network shows the error once, under the field.
8. With the keyboard open, the field and its Search action are visible on a 393 × 852 viewport at default size and at large text.
9. Android: system back during an attempt cancels it.
10. **Nothing kept after a cancel, both platforms.** After any Cancel that ends signed-out, at each step of criterion 2 and at the fence of criterion 3, the token store is empty: the fake store holds no grant and its write count for the cancelled attempt is 0. Tested in `KoderaSignInServiceTests` and in `AppSessionModelTests` / `SessionControllerTests`.
11. Android: `cancelSignIn` never runs on the main thread. A test with a service whose `cancelSignIn` asserts it is off the main thread passes.
12. Visual proof (README rule 7):
    - `p0-entry-<platform>-signing-in-{dark,light,large}.png`, showing one indicator and Cancel;
    - `p0-entry-<platform>-search-keyboard-{dark,large}.png`, with the field visible;
    - `p0-entry-<platform>-search-offline-dark.png`.

## 7. Tests to add

- iOS:
  - `KoderaSignInServiceTests` / `AppAuthBackendTests`: cancel during discovery (the sheet never opens), while presenting, during the exchange, during the revocation wait; the three fence cases of criterion 3; late completion; criterion 10.
  - `AppSessionModelTests`: Cancel from each step; the ticket invalidated on `true` and kept on `false`; notice cleared on a new attempt; criterion 10. If a test listed in `validate-app-session-results.py` `EXPECTED_METHODS` changes, update the list in the same pull request.
  - `OrganisationEntryModelTests` (new file): lookup cancel.
- Android:
  - `KoderaSignInServiceTests`: the three fence cases of criterion 3; cancel during `wipeHeld` and `awaitRevocation`; criterion 10.
  - `BrowserStepTests`: a pre-cancelled attempt cannot claim the step; a cancel and a claim racing leave either no claim or a cancelled one.
  - `OrganisationEntryViewModelTests`: `cancelCommunityAccess()` during the Community lookup (its answer never reaches `onVerified`); `cancelLookup()` during a manual search; the notice-clear callback fires at the start.
  - `SessionControllerTests` / `SignInBrowserTests`: cancel at each step, including during `ensurePreviousSessionWipedOnWorker()`; the ticket invalidated on `true` and kept on `false`; criteria 10 and 11; back during sign-in.
  - No snapshot or Compose UI test is required in V1 (README rule 7); the harness lands with p0-testinfra in the same wave. Simulator captures are the visual proof.

## 8. Security notes

- Review: the security angle and the dedicated security audit (Lead answer 6), because this lane changes when tokens are stored.
- Cancel must never put the app in a state that a normal cancel or failure cannot reach today. It reuses the existing cancelled path (`SignInFailure.cancelled` on iOS; `SignInFailure.CANCELLED`, `SessionPhase` and the `stranded` rule on Android). It adds no new terminal state and no new wipe path.
- R3 is the only guarantee that a cancelled attempt stores nothing: the service attempt is keyed by the controller's ticket, a Cancel that comes before the attempt reaches the service is remembered, and the check and the store write sit in one critical section. The screen says "Sign-in cancelled." only when the service has answered `true` or never saw the attempt, so the screen and the token store never disagree. Tests prove the store is empty after every Cancel that ends signed-out (criteria 3 and 10).
- The browser never opens after a Cancel the service answered `true` (R3, sticky cancel), so no page issues a grant that the app would then drop.
- A cancelled grant is dropped, not revoked, as the existing policy does for refused or late exchanges: revoking would end the member's sessions on every device.
- The AppAuth `flow` slot is always released after Cancel, so the next sign-in is never refused with `unavailable` (`AppAuthBackend.present`, `guard flow == nil`).
- No change to PKCE, `state`, the issuer check, the redirect scheme or the browser choice.
