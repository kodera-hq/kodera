# p0-conv: a failed send stays visible, with Retry and Delete

Status: Planned. Wave V2. Ticket 0.12. Security-relevant: unsent message bodies are kept in memory, bound to the session, so it gets the security-angle review and the dedicated security audit (README rule 8).

## 1. Problem

Findings: COV-02 (P0), MSG-27.

What a member sees today, after the V0 fixes. V0 removed the false "drafts stay queued locally" text on both platforms, and a failed send shows on its row as "Not sent. Tap to retry." But the failed message itself is **dropped without a word**:

- iOS: `ChannelConversationModel` keeps failed sends in `failedOutbounds` (`App/ChannelConversationView.swift:55`). `clear()` (`:524-546`) empties it when the member leaves the channel or the conversation closes. Reopening the channel shows no trace of the unsent message.
- Android: `ChannelConversationController.failedOutbounds` (`session/ChannelConversationScreen.kt:178`) is emptied the same way in `clear()` (`:670-680`).
- The only action is retry. Nothing removes a message the member no longer wants to send.

## 2. Required behaviour (iOS and Android), Lead decision 5

Phase 0 keeps the **honest text with Retry**. There is no automatic resend.

R1. A message whose send failed shows, on its own row in the timeline, the status "Not sent" and two actions: **Retry** and **Delete**.

R2. **It is never dropped silently while the app runs.** It survives:
- leaving the channel and opening it again;
- opening another channel;
- switching tabs;
- the app going to the background and coming back;
- the conversation being rebuilt after a session renewal, as long as the signed-in session is the same.

When the channel is opened again, its failed messages reappear at the end of the timeline, in the order they were written, with their reply target and attachments.

R3. A failed message disappears in exactly these cases:
- Retry succeeds: it becomes a normal sent message, as today;
- the member chooses Delete;
- the member signs out, or the session ends or changes (account, organisation);
- the app process ends.

R4. Retry keeps the V0 rule: it is enabled only when `canRetrySend` is true (iOS `ChannelConversationView.swift:147-149`; Android `ChannelConversationScreen.kt:286-287`). `canRetrySend` is false for several reasons, and the row says only what is true. The hint follows the channel status the conversation already computes (iOS `channelStatusKey`, `:96-101`; Android `headerStatusRes`, `:281-284`):

| Why Retry is disabled | Channel status today, iOS (`channelStatusKey`) | Channel status today, Android (`headerStatusRes`) | Hint on the failed row |
|---|---|---|---|
| The connection is lost | `conversation.status_connection_lost` (`:99`) | `R.string.conversation_status_refresh_failed`, set as `syncStatusRes` after a failed refresh (`ChannelConversationScreen.kt:511-517`) and returned through `headerStatusRes` | `conversation.failed.offline_hint` ("Try again when you’re back online.") |
| The channel is confidential, its confidentiality is unknown, or it does not accept plain messages | `conversation.status_secure_transport_required` (`:98`, `:100`) | `R.string.conversation_status_secure_transport_required` (`:284`) | `conversation.failed.blocked_hint` ("This message can’t be sent here any more. You can delete it.") |
| The channel is still loading (no status yet, `plaintextAllowed` still false), or the app is in the background | none | none | no hint. Retry is disabled until loading ends |

The two platforms name the connection-loss status differently, and README rule 5 does not map one to the other: Android has no `conversation_status_connection_lost` key. Each platform matches its own identifier from this table; neither adds a key for it.

Retry reuses the existing `retryFailedMessage` path: same transaction id and same attachment handling.

R5. Delete removes the message at once, with no confirmation: it was never sent, and nobody else saw it. VoiceOver and TalkBack announce "Unsent message deleted."

R6. Accessibility: the row is one VoiceOver or TalkBack element whose value includes "Not sent". Retry and Delete are reachable as custom actions (iOS `accessibilityActions`; Android `customActions`) and as visible buttons of at least 44 pt / 48 dp.

R7. **No new promise.** No text says the app will send later, by itself, or keep the message after the app closes.

### Where the failed sends live

R8. Failed sends move from the conversation model into a store owned by the signed-in session. On iOS that is `AppSessionModel` or a small type it owns; on Android it is `SessionController` or a type it owns. Entries are keyed by organisation id and channel id. The conversation model reads its channel's entries when it starts, and writes there when a send fails, is retried, succeeds or is deleted. `clear()` no longer erases the store. It only detaches.

R9. Memory only. Nothing is written to disk, keychain, keystore, `UserDefaults`, `SharedPreferences` or a saved-state bundle.

## 3. Out of scope

- A persistent send queue with automatic resend when the network returns. That is Phase 3 (offline mode, plan §3).
- Failed edits, reactions and redactions, which keep their current behaviour.
- A badge in the channel list showing that a channel has unsent messages (Phase 3).
- Any change to existing conversation copy (p0-copy).

## 4. Files allowed

| iOS (`apps/ios/`) | Android (`apps/android/`) |
|---|---|
| `App/ChannelConversationView.swift` | `app/src/main/kotlin/io/kodera/android/session/ChannelConversationScreen.kt` |
| `App/AppSessionModel.swift` (store ownership, wiring at channel open and close, clearing at sign-out) | `…/session/SessionController.kt` (the same) |
| `App/FailedSendStore.swift` (new, optional) | `…/session/FailedSendStore.kt` (new, optional) |
| `packages/KoderaClient/Sources/KoderaClient/MatrixTimelineReducer.swift`: add one entry point that removes a single failed optimistic message by transaction id (none exists today). Re-showing a stored failed message on reopen uses the existing `enqueueOptimisticSend` then `markOptimisticFailed` | `client/src/main/kotlin/io/kodera/android/client/MatrixTimelineReducer.kt` (the same) |
| `AppTests/{AppSessionModelTests,ConversationSceneLifecycleTests,Wave5ParitySurfaceTests}.swift`; new `packages/KoderaClient/Tests/KoderaClientTests/MatrixTimelineReducerFailedSendTests.swift` | `app/src/test/…/session/{SessionControllerTests,NativeCallConversationTests,Wave5ParitySessionTests}.kt`; new `client/src/test/…/client/MatrixTimelineReducerFailedSendTests.kt` |
| `scripts/ci/validate-app-session-results.py` (if a listed test changes) | |
| `App/Resources/Localizable.xcstrings` (add `conversation.failed.*` only) | `app/src/main/res/values/strings.xml`, `values-en/strings.xml` (add `conversation_failed_*` only) |

`MatrixRoomClient` and `MainActivity.kt` are not changed: the store is reached through the session. Earlier and later waves: `AppSessionModel.swift`, `SessionController.kt` and `validate-app-session-results.py` belong to p0-entry (V1) and p0-blocking (V3); the conversation files go to p0-copy (V4).

## 5. Strings

| Key (iOS) | French | English |
|---|---|---|
| `conversation.failed.status` | Non envoyé | Not sent |
| `conversation.failed.retry` | Réessayer | Try again |
| `conversation.failed.delete` | Supprimer | Delete |
| `conversation.failed.offline_hint` | Réessayez quand la connexion revient. | Try again when you’re back online. |
| `conversation.failed.blocked_hint` | Ce message ne peut plus être envoyé ici. Vous pouvez le supprimer. | This message can’t be sent here any more. You can delete it. |
| `conversation.failed.deleted` | Message non envoyé supprimé. | Unsent message deleted. |
| `conversation.failed.actions` | Actions pour le message non envoyé | Actions for the unsent message |

The existing `conversation.delivery_failed` ("Not sent. Tap to retry.") is no longer displayed. p0-copy deletes it in V4. Android pins it in `PINNED_COPY`, so p0-copy removes that pin too.

## 6. Acceptance criteria

1. Send fails, leave the channel, reopen it: the message is there with "Not sent", Retry and Delete (test with a fake transport).
2. The same after opening another channel in between, and after a background and foreground cycle.
3. Retry while connected sends it. The row becomes a sent message, and the store no longer holds it.
4. Delete removes it from the timeline and the store. The announcement fires.
5. Sign out, then sign in again with the same or another account: no failed message from before remains.
6. With the connection lost (iOS status `conversation.status_connection_lost`; Android `headerStatusRes == R.string.conversation_status_refresh_failed`, reached through a real failed refresh), Retry is disabled and the offline hint is shown. With the channel confidential, Retry is disabled and the blocked hint is shown. While the reopened channel is still loading, Retry is disabled and **no** hint is shown. Delete works in all three cases.
7. Static check: no write of message bodies to persistent storage (review, plus a test that the store type has no persistence dependency).
8. Visual proof (README rule 7): `p0-conv-<platform>-failed-row-{dark,light,large}.png`, and `p0-conv-<platform>-failed-row-offline-dark.png`.
9. Snapshots (wave V2, with p0-testinfra): the failed row in dark, light and large, on both platforms.

## 7. Tests to add

- iOS (`KoderaAppTests`, plus `KoderaClientTests` for the reducer):
  - a store unit test (add, retry-success removes, delete, clear on session end, keyed by organisation and channel);
  - `ChannelConversationModel` close-reopen with a fake transport;
  - an `AppSessionModel` sign-out test that clears the store. Update `validate-app-session-results.py` if a listed test changes;
  - the three hint cases of criterion 6, each driven to its real status (`conversation.status_connection_lost`, `conversation.status_secure_transport_required`, none), not to a hand-set key;
  - `MatrixTimelineReducerFailedSendTests`: remove one failed message; re-inject keeps order, reply target and attachments.
- Android:
  - a store JVM test;
  - `ChannelConversationController` close-reopen with a fake transport;
  - `SessionControllerTests`: sign-out and account switch clear the store.
  - the three hint cases of criterion 6, each driven to its real status (a failed refresh giving `conversation_status_refresh_failed`, a confidential channel giving `conversation_status_secure_transport_required`, a channel still loading giving none);
  - `MatrixTimelineReducerFailedSendTests` (the same cases as iOS);
  - `NativeCallConversationTests` and the V0 retry tests still pass.

## 8. Security notes

- Unsent bodies and staged attachment bytes stay **in process memory only**. They are never persisted, logged or sent to analytics or crash reports.
- The store is bound to the signed-in session. iOS uses the session fence: `SessionFence` / `fence.invalidate()`. Android uses the session owner fence. A new session (account or organisation) starts with an empty store. The old store is released before the new session's first render.
- Entries are keyed by organisation **and** channel. A failed message can never appear in another channel or another organisation's workspace.
- Retry goes through the existing send path, with its confidentiality checks (`status_secure_transport_required`). A failed message for a channel that has since become confidential cannot be retried; it shows the blocked hint and can only be deleted. A failed message for a channel that has left the workspace is never shown again, because the channel cannot be opened; it is released with the session.
- Review: the security angle and the dedicated security audit (README rule 8).
