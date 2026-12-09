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

R2. **Cancel, on both platforms, at every step.** While an attempt runs, a secondary "Cancel sign-in" button sits directly under the busy button. Pressing it:
- cancels the Community lookup if it is still running (iOS `cancelQuickEntry()`; Android `cancelLookup()`);
- closes the browser step if it is open (iOS: AppAuth `flow.cancel`; Android: the existing `cancelAuthorization`);
- abandons the code exchange if it has started;
- calls the sign-in service's new `cancelSignIn()` (R3), which guarantees that no grant from this attempt is stored after it returns `true`;
- returns to the signed-out entry screen with the neutral notice "Sign-in cancelled." (existing `signin.cancelled`).

The start buttons stay disabled, not hidden, until the cancelled attempt has fully returned, so a new attempt never meets the service's `inProgress` refusal. On both platforms that refusal today leaves the screen without a notice.

R3. **Pre-storage fence, identical on both platforms.**
- The sign-in service (`SignInService` / `KoderaSignInService`) gains `cancelSignIn() -> Bool`. It marks the **current** attempt cancelled and asks the backend to stop.
- The service reads that mark **immediately before storing the grant, inside the same critical section as the store write**: Android, under `lock` in `signInAccepted`, just before `persist(grant)`; iOS, in the actor, after `backend.authorize` returns and before `persist(grant)` in `authorizeAndKeep`, with no suspension point between the check and the write. A marked attempt throws `cancelled` and drops the grant. It does not revoke it, in line with the existing policy for refused and cancelled exchanges (`AppAuthBackend.kt:172-173`).
- `cancelSignIn()` returns `false` when the attempt already stored its grant. Cancel then came too late: the attempt finishes as a normal sign-in, and the member is signed in. No new wipe path is added for this case.
- The mark belongs to one attempt. It is cleared when the next attempt starts.

R4. **Per-attempt completion.** Each attempt carries a ticket (Android: a new `Any()` held by `SessionController`; iOS: the existing `AuthenticationContext` from `channels.beginAuthentication()`). The completion is applied only if its ticket is still current. A completion from a cancelled or superseded attempt changes nothing on screen.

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
| `packages/KoderaAuth/Sources/KoderaAuth/SignInService.swift` (protocol: `cancelSignIn`) | `client/src/main/kotlin/io/kodera/android/client/SignIn.kt` (interface: `cancelSignIn`) |
| `packages/KoderaAuth/Sources/KoderaAuth/KoderaSignInService.swift` (the R3 fence) | `client/src/main/kotlin/io/kodera/android/client/KoderaSignInService.kt` (the R3 fence) |
| `packages/KoderaAuth/Sources/KoderaAuth/{AuthorizationBackend,AppAuthBackend}.swift` (a cancel entry point that reaches `flow.cancel` and the exchange) | `client/src/main/kotlin/io/kodera/android/client/AuthorizationBackend.kt` and `app/src/main/kotlin/io/kodera/android/auth/AppAuthBackend.kt` (only if the R3 cancel needs a backend signature change; `cancelAuthorization` already exists) |
| | `app/src/main/kotlin/io/kodera/android/MainActivity.kt` (the entry wiring, `:111-128`) |
| `packages/KoderaAuth/Tests/KoderaAuthTests/{KoderaSignInServiceTests,AppAuthBackendTests}.swift` and their fakes | `client/src/test/…/client/KoderaSignInServiceTests.kt` and its fake backend |
| `AppTests/AppSessionModelTests.swift` | `app/src/test/…/session/{SessionControllerTests,SignInBrowserTests}.kt`, `app/src/test/…/entry/OrganisationEntryViewModelTests.kt`, `app/src/test/…/auth/BrowserStepTests.kt` |
| `scripts/ci/validate-app-session-results.py` (if a listed test is renamed or added) | |
| `App/Resources/Localizable.xcstrings` (add `signin.cancel*` only) | `app/src/main/res/values/strings.xml`, `values-en/strings.xml` (add `signin_cancel_hint` only) |

`OrganisationEntryModel` tests go in a new file (`AppTests/OrganisationEntryModelTests.swift`), because `Wave5ParitySurfaceTests.swift` belongs to p0-shell in this wave. Any other `SignInService` fake in the test trees gets the new method through a default implementation, not an edit. Later waves: `AppSessionModel.swift`, `SessionController.kt` and `validate-app-session-results.py` go to p0-conv (V2) and p0-blocking (V3); `MainActivity.kt` to p0-theme (V2) and p0-blocking (V3).

## 5. Strings

| Key (iOS) | Android | French | English |
|---|---|---|---|
| `signin.cancel` (new on iOS) | `signin_cancel` (exists, unchanged) | Annuler la connexion | Cancel sign-in |
| `signin.cancel_hint` | `signin_cancel_hint` | Arrête la connexion en cours. Vous pourrez réessayer. | Stops signing in. You can try again. |

Existing keys used without change: `signin.in_progress`, `signin.cancelled`, the `discovery.*` messages. Once this lane stops using `welcome.community_connecting`, p0-copy deletes it as a dead key. No `entry.*` key is needed. The prefix stays reserved.

## 6. Acceptance criteria

1. During a Community sign-in, at every step, the screen shows one progress indicator and one Cancel. The Android test uses a fake backend that holds the browser step. iOS uses a hosted `OrganisationEntryModel` / `AppSessionModel` test with a held backend.
2. Cancel during the lookup, during the browser step and during the code exchange each lead to signed-out with `signin.cancelled`. No token is stored, and the session vault is untouched.
3. **Fence test, both platforms** (`KoderaSignInServiceTests`): a fake backend returns a grant, and `cancelSignIn()` is called after `authorize` returns and before the store write (the fake store blocks on its first `save` until the test releases it, or the fake backend calls `cancelSignIn()` just before returning). The store's write count stays 0, the attempt fails `cancelled`, and `cancelSignIn()` returned `true`. A second case calls `cancelSignIn()` after the write: it returns `false` and the session is kept.
4. A completion from a cancelled attempt never changes the screen, even when a new attempt has started (R4).
5. After Cancel, the start buttons are disabled until the cancelled attempt returns; a new attempt then starts normally and never ends with no notice.
6. Starting any new attempt clears the previous notice: "Sign-in cancelled." is never visible together with "Signing in…".
7. A search with no network shows the error once, under the field.
8. With the keyboard open, the field and its Search action are visible on a 393 × 852 viewport at default size and at large text.
9. Android: system back during an attempt cancels it.
10. Visual proof (README rule 7):
    - `p0-entry-<platform>-signing-in-{dark,light,large}.png`, showing one indicator and Cancel;
    - `p0-entry-<platform>-search-keyboard-{dark,large}.png`, with the field visible;
    - `p0-entry-<platform>-search-offline-dark.png`.

## 7. Tests to add

- iOS:
  - `KoderaSignInServiceTests` / `AppAuthBackendTests`: cancel while presenting, cancel during exchange, the fence cases of criterion 3, late completion.
  - `AppSessionModelTests`: `cancelSignIn` from each phase, the attempt ticket, notice cleared on a new attempt. If a test listed in `validate-app-session-results.py` `EXPECTED_METHODS` changes, update the list in the same pull request.
  - `OrganisationEntryModelTests` (new file): lookup cancel.
- Android:
  - `KoderaSignInServiceTests`: the fence cases of criterion 3.
  - `OrganisationEntryViewModelTests`: Community lookup cancel; the notice-clear callback fires at the start.
  - `SessionControllerTests` / `SignInBrowserTests`: cancel at each step; the attempt ticket; back during sign-in.
  - No snapshot or Compose UI test is required in V1 (README rule 7); the harness lands with p0-testinfra in the same wave. Simulator captures are the visual proof.

## 8. Security notes

- Review: the security angle and the dedicated security audit (Lead answer 6), because this lane changes when tokens are stored.
- Cancel must never put the app in a state that a normal cancel or failure cannot reach today. It reuses the existing cancelled path (`SignInFailure.cancelled` on iOS; `SignInFailure.CANCELLED`, `SessionPhase` and the `stranded` rule on Android). It adds no new terminal state and no new wipe path.
- R3 is the only guarantee that a cancelled attempt stores nothing: the check and the store write sit in one critical section. Tests prove the store's write count (criterion 3).
- A cancelled grant is dropped, not revoked, as the existing policy does for refused or late exchanges: revoking would end the member's sessions on every device.
- The AppAuth `flow` slot is always released after Cancel, so the next sign-in is never refused with `unavailable` (`AppAuthBackend.present`, `guard flow == nil`).
- No change to PKCE, `state`, the issuer check, the redirect scheme or the browser choice.
