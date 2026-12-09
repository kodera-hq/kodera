# p0-entry: one sign-in indicator, Cancel, one notice, field above the keyboard

Status: Planned. Wave V1. Ticket 0.10. Security-relevant: it touches the sign-in path.

## 1. Problem

Findings: RT-03, RT-05, ONB-05, AND-05, AND-06, AND-07.

What a member sees today on the entry screen (`App/OrganisationEntryView.swift`; Android `entry/OrganisationEntryScreen.kt`).

**Several indicators at once.**
- iOS: the Community button shows a spinner and "Connecting…" (`:210-216`). The bottom of the screen also shows a second spinner, "Signing in…" (`sessionNotice`, `:451-470`).
- Android: the busy label in the button (`:279`, `:290`), a "Connecting…" caption (`:293-296`), and a third row with a spinner, "Signing in…" and Cancel (`:304-316`).

**No Cancel on iOS.** `AppSessionModel.signIn` (`App/AppSessionModel.swift:284-353`) has no cancel path. `AppAuthBackend.present` (`packages/KoderaAuth/Sources/KoderaAuth/AppAuthBackend.swift:121-147`) waits on a continuation. Only a 600-second watchdog ever cancels the browser flow. Android has `SessionController.cancelSignIn` (`:330-333`), but it covers only the browser phase, not the Community lookup before it.

**Contradictory notices.** Android clears `notice` only in `SessionController.signIn` (`:404`). The Community path first runs a lookup (`OrganisationEntryViewModel.startCommunityAccess`, `:86-107`), so "Sign-in cancelled." stays on screen during the new "Connecting…" (AND-05). Errors appear in two styles in two places: a red container (`quickEntryError`, `:297-303`) and neutral text inside the expandable search (`:162-168`). The offline message can show twice (AND-06).

**Field under the keyboard.**
- iOS: the organisation field (`:283-302`) is in a `ScrollView` (`:60`) with no `ScrollViewReader`. When the keyboard opens, nothing scrolls to the field (RT-03).
- Android: expanding "Join another workspace" (`AnimatedVisibility`, `:147`) neither focuses the field nor scrolls, and the Search button stays under the keyboard (AND-07).

## 2. Required behaviour (iOS and Android)

R1. **One indicator.** From the tap that starts an attempt to its end, the screen shows exactly one progress indicator: inside the button that started the attempt. An attempt is the Community lookup, then the browser step, then the code exchange. The button's label is "Signing in…" (existing key `signin.in_progress` / `signin_in_progress`). No separate caption and no bottom spinner. The other start buttons are disabled while it runs.

R2. **Cancel, on both platforms, at every step.** While an attempt runs, a secondary "Cancel sign-in" button sits directly under the busy button. Pressing it:
- cancels the Community lookup if it is still running;
- closes the browser step if it is open (iOS: AppAuth `flow.cancel`; Android: the existing `cancelAuthorization`);
- abandons the code exchange if it has started. Any tokens it later returns are discarded and never stored;
- returns to the signed-out entry screen with the neutral notice "Sign-in cancelled." (existing `signin.cancelled`).

The result is the same as closing the system sign-in sheet today. A completion that arrives after Cancel changes nothing: the existing context or ticket fence rejects it.

R3. **System back (Android).** While an attempt runs, system back does what Cancel does. Otherwise back keeps its current behaviour. iOS has no equivalent.

R4. **One notice.** The entry screen has one notice area, directly under the start buttons, showing at most one message. Errors use the error style (`badSoft` / `badInk`). "Cancelled" and "session ended" use the neutral style (`ink2`). The notice is **cleared when any new attempt starts**: Community, Create account, sign-in after a manual search, or a new manual search.

R5. **Search errors belong to the field.** The result of a manual search sits directly under the field and nowhere else: no match, invalid input, or "Kodera can't be reached". On Android this uses `supportingText` with `isError`. On iOS it is a text under the field, announced once. A network failure is shown once, in one place.

R6. **The field is never under the keyboard.**
- Opening "Join another workspace", or focusing the field, scrolls so that the field and its Search action sit above the keyboard. They stay there while typing. The keyboard's Search key submits.
- iOS: `ScrollViewReader` with `scrollTo(_:anchor:)` when focus changes.
- Android: on expand, `focusRequester.requestFocus()` plus a `BringIntoViewRequester` on the field and its button, inside the existing `imePadding`.

R7. **Accessibility.** The busy button announces "Signing in…" once. Cancel is reachable by VoiceOver and TalkBack, with a target of at least 44 pt / 48 dp and the hint `signin.cancel_hint`. The spinner itself stays silent, as today.

## 3. Out of scope

- The welcome screen redesign: single primary call to action, wordmark colour, "Create account" as a link, "Secure sign-in at kodera.io" (ONB-05, ONB-06, ONB-07, VIS-20). Planned for Phase 1 and Phase 2.
- "Join a workspace" as a pushed screen (ONB-14, Phase 2). Any change to existing copy (p0-copy).
- The first-launch storage notice (ONB-02). The behaviour of the system sign-in sheet itself. Identity-provider pages.

## 4. Files allowed

| iOS (`apps/ios/`) | Android (`apps/android/`) |
|---|---|
| `App/OrganisationEntryView.swift` | `app/src/main/kotlin/io/kodera/android/entry/OrganisationEntryScreen.kt` |
| `App/OrganisationEntryModel.swift` | `…/entry/OrganisationEntryViewModel.kt`, `…/entry/OrganisationEntryState.kt` |
| `App/AppSessionModel.swift` (add `cancelSignIn()`, near `signIn`) | `…/session/SessionController.kt` (`cancelSignIn` and `notice` handling only) |
| `packages/KoderaAuth/Sources/KoderaAuth/{AuthorizationBackend,AppAuthBackend,KoderaSignInService,SignInService}.swift` (add a cancel entry point) | `app/src/main/kotlin/io/kodera/android/MainActivity.kt` (entry wiring hunk, `:111-125` *(m0)*) |
| `App/Resources/Localizable.xcstrings` (add `signin.cancel*` only) | `app/src/main/res/values/strings.xml`, `values-en/strings.xml` (add `signin_cancel_hint` only) |
| `scripts/ci/validate-app-session-results.py` (if a listed test is renamed) | |

Shared with other lanes: `AppSessionModel.swift` and `SessionController.kt` (p0-blocking in V2; rebase), `MainActivity.kt` (p0-theme and p0-blocking, separate hunks), and the catalogues.

## 5. Strings

| Key (iOS) | Android | French | English |
|---|---|---|---|
| `signin.cancel` (new on iOS) | `signin_cancel` (exists, unchanged) | Annuler la connexion | Cancel sign-in |
| `signin.cancel_hint` | `signin_cancel_hint` | Arrête la connexion en cours. Vous pourrez réessayer. | Stops signing in. You can try again. |

Existing keys used without change: `signin.in_progress`, `signin.cancelled`, the `discovery.*` messages. Once this lane stops using `welcome.community_connecting`, p0-copy deletes it as a dead key. No `entry.*` key is needed. The prefix stays reserved.

## 6. Acceptance criteria

1. During a Community sign-in, at every step, the screen shows one progress indicator and one Cancel. The Android test uses a fake backend that holds the browser step. iOS uses a hosted `OrganisationEntryModel` / `AppSessionModel` test with a held backend.
2. Cancel during the lookup, during the browser step and during the code exchange each lead to signed-out with `signin.cancelled`. No token is stored, and the session vault is untouched (`KoderaSignInServiceTests`, `SessionControllerTests`).
3. A late success after Cancel leaves the app signed out.
4. Starting any new attempt clears the previous notice: "Sign-in cancelled." is never visible together with "Signing in…".
5. A search with no network shows the error once, under the field.
6. With the keyboard open, the field and its Search action are visible on a 393 × 852 viewport at default size and at large text.
7. Android: system back during an attempt cancels it.
8. Visual proof (README rule 7):
   - `p0-entry-<platform>-signing-in-{dark,light,large}.png`, showing one indicator and Cancel;
   - `p0-entry-<platform>-search-keyboard-{dark,large}.png`, with the field visible;
   - `p0-entry-<platform>-search-offline-dark.png`.

## 7. Tests to add

- iOS:
  - `KoderaSignInServiceTests` / `AppAuthBackendTests`: cancel while presenting, cancel during exchange, late completion.
  - `AppSessionModelTests`: `cancelSignIn` from each phase, notice cleared on a new attempt. If a test listed in `validate-app-session-results.py` `EXPECTED_METHODS` changes, update the list in the same pull request.
  - `OrganisationEntryModel`: lookup cancel.
- Android:
  - `OrganisationEntryViewModelTests`: Community lookup cancel; the notice-clear callback fires at the start.
  - `SessionControllerTests` / `SignInBrowserTests`: cancel at each step; back during sign-in.
  - From V2, with p0-testinfra: compose UI tests for one indicator and for `supportingText`.

## 8. Security notes

- Cancel must never put the app in a state that a normal cancel or failure cannot reach today. It reuses the existing cancelled path (`SignInFailure.cancelled` on iOS; `SessionPhase` and the `stranded` rule on Android). It adds no new terminal state and no new wipe path.
- Tokens from an exchange that finishes after Cancel are dropped before storage. The fence or ticket check runs before any keychain or keystore write. Tests prove that no token store write happens.
- The AppAuth `flow` slot is always released after Cancel, so the next sign-in is never refused with `unavailable` (`AppAuthBackend.present`, `guard flow == nil`).
- No change to PKCE, `state`, the issuer check, the redirect scheme or the browser choice.
