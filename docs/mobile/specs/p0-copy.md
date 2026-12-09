# p0-copy: purge the jargon, and the copy review requalified

Status: Planned. Wave V3, first pull request on each platform. Tickets 0.7 (purge) and 0.14.

## 1. Problem

Findings: COPY-01 (P0), IA-02 (P0), COPY-03, COPY-08, MSG-29, VIS-17.

What a member sees today: technical and inconsistent wording on most screens. See [p0-jargonci §1](p0-jargonci.md#1-problem) for examples and measured counts.

The audit's copy review (a CSV of 753 rows, kept with the audit outside this repository) gives each key one verdict:

| | Rows | "OK" | Rewrite | Delete |
|---|---|---|---|---|
| iOS `Localizable.xcstrings` | 363 | 65 | 91 | 207 |
| iOS `InfoPlist.xcstrings` | 3 | 1 | 2 | 0 |
| Android `strings.xml` | 387 | 80 | 103 | 204 |

The review was written **before** two Lead decisions:
- **Decision 2:** the test cards move to a DEBUG-only Developer diagnostics screen, and **their keys stay**.
- **Decision 3:** `CommunityWorkspaceCard` is deleted.

It is also stale for `conversation.*`, which the V0 pull requests changed. This specification requalifies it. "Delete" now means only the keys of modules really removed (0.6, 0.11), dead keys, and the keys of a few release elements this lane removes.

## 2. Required behaviour

### 2.1 Requalified counts

These were computed from each key's references in the source at the V0 heads, *(m0)*, assuming the V1 and V2 lanes land as specified. A key's fate follows from where it is referenced:
- only from a deleted module: deleted;
- from nowhere: dead;
- only from DEBUG code: kept;
- otherwise: release.

#### iOS (`Localizable.xcstrings`, 363 review rows)

| Outcome | Keys | Detail |
|---|---|---|
| Already removed by V0 | 3 | `conversation.retry_send`, `conversation.status_live`, `conversation.status_offline` |
| **Deleted**, module removed (0.6, 0.11) | 50 | all 21 `community.*`; `invite.open_button`; `proximity.voluntary_start_call`; the 27 `proximity.*` keys used only by the deleted `ProximityCheckInCard.swift` (`proximity.ble_*`, `proximity.consent_*`, `proximity.online_*`, `proximity.title`, `proximity.description`, `proximity.notice`, `proximity.safe`, `proximity.need_assistance`, `proximity.muster_point`, `proximity.cancel`, `proximity.prepare`, `proximity.local_draft`, `proximity.not_sent`, `proximity.unprovisioned`, `proximity.duty_cycle_disclosure`) |
| **Deleted**, dead key | 5 | `discovery.status`, `organisation.title`, `proximity.voluntary_consent_grant`, `proximity.voluntary_start`, `workspace.readonly_hint` |
| **Deleted** with the release element that shows it | 9 | `workspace.open_channel_hint`, `workspace.updated` (neither shown nor announced), `workspace.room_ready`, `workspace.channel_text`, `workspace.open_channel_action` (the whole row is the button), `conversation.companion_audio_badge`, `proximity.voluntary_ble_badge`, `proximity.voluntary_live_ready`, `proximity.voluntary_workspace_badge` |
| **Kept, DEBUG-only** (no change, whatever the review says) | 154 | review "delete" 140, "rewrite" 3, "OK" 11. By prefix: `preferences` 54, `sound` 24, `invite` 20, `voice` 17, `poll` 14, `callkit` 12, `docs` 6, `passkey` 5, `signin.development*` 2 |
| **Rewritten** | 88 | 84 review rewrites in release code, plus 4 the review marked "delete" whose element stays until Phase 2 or 3: `workspace.refresh`, `conversation.sync_refresh`, `workspace.tab_proximity`, `proximity.voluntary_open_thread` |
| Kept unchanged | 54 | 53 review "OK", plus `conversation.status_connecting` as V0 wrote it ("Loading messages…") |
| **InfoPlist.xcstrings** | 2 rewritten, 1 kept | |

Also: V0 added 3 keys the review never saw (`conversation.load_failed`, `conversation.load_retry`, `conversation.status_connection_lost`). This lane reviews them against the glossary.

**In short, for iOS: 64 keys really deleted, not 207. 88 rewritten, plus 2 in InfoPlist. 154 kept as DEBUG-only.**

#### Android (`strings.xml`, 387 review rows)

| Outcome | Keys | Detail |
|---|---|---|
| Already removed by V0 | 3 | `conversation_back_to_channels`, `conversation_status_live`, `conversation_status_offline` |
| **Deleted**, module removed (0.6, 0.11) | 53 | all 22 `community_*` (including `community_private_internal_badge`); `invite_open_button`; `proximity_voluntary_start_call`; the 29 `proximity_*` keys used only by the deleted `ProximityCheckInCard.kt` (`proximity_v2_*`, `proximity_title`, `proximity_scope`, `proximity_shown_as`, `proximity_notice`, `proximity_safe`, `proximity_need_assistance`, `proximity_muster_point`, `proximity_queued`, `proximity_failed`, `proximity_crypto_unavailable`, `proximity_unprovisioned`) |
| **Deleted**, dead key | 2 | `proximity_voluntary_consent_grant`, `proximity_voluntary_start` |
| **Deleted** with the release element | 7 | `workspace_open_channel_hint`, `workspace_updated`, `workspace_room_ready` (mapped in `SessionController.kt:143`), `workspace_channel_text`, `workspace_open_channel_action`, `conversation_companion_audio_badge`, `proximity_voluntary_live_ready` |
| **Kept, DEBUG-only** | 167 | review "delete" 139, "rewrite" 8, "OK" 20. By prefix: `preferences` 51, `telecom` 25, `invite` 22, `sound` 21, `voice` 19, `passkey` 12, `poll` 12, `docs` 5 |
| **Rewritten** | 94 | 90 review rewrites, plus `workspace_refresh`, `conversation_sync_refresh`, `workspace_tab_proximity`, `proximity_voluntary_open_thread` |
| Kept unchanged | 61 | 60 review "OK", plus `conversation_status_connecting` as V0 wrote it |

V0 also added 3 unreviewed keys: `conversation_back`, `conversation_load_error`, `conversation_status_refresh_failed`.

**In short, for Android: 62 keys really deleted, not 204. 94 rewritten. 167 kept as DEBUG-only.**

These numbers assume p0-shell makes `ChannelInviteSheet` DEBUG-only (its R5 and R7). If the Lead deletes the sheet instead, the `invite` keys (20 on iOS, 22 on Android) move from "kept" to "deleted".

### 2.2 Rules

R1. **Delete** every key in the "Deleted" rows, together with the UI element that displays it, where there is one. Also delete every key the V1 and V2 lanes left unreferenced, for example `welcome.community_connecting` after p0-entry and `conversation.delivery_failed` after p0-conv. Remove the matching `PINNED_COPY` entries in the same change. Android pins `workspace_open_channel_hint`, `conversation_companion_audio_badge`, `conversation_delivery_failed` and `conversation_retry_send` *(m0)*.

R2. **Add a dead-key rule** to both checkers: every catalogue key has at least one reference, release or DEBUG, as defined in [p0-jargonci §2.3](p0-jargonci.md#23-debug-only-exemption-lead-decision-2). Add a self-test case.

R3. **Rewrite** the 88 iOS keys (plus 2 in InfoPlist) and the 94 Android keys. The review's proposed FR and EN text is the target, under these rules:
- the glossary (below) wins over any review proposal;
- for `conversation.*`, the V0 text wins over the review, unless it breaks the glossary or the jargon check;
- the same concept gets the **same words on iOS and Android** in each language. A platform name ("Apple", "Android") is the only allowed difference;
- `session.sign_out_hint` stays as pinned. Its wording waits for the security decision T3 on what sign-out revokes;
- the four kept elements read: `workspace.refresh` "Actualiser" / "Refresh"; `conversation.sync_refresh` "Actualiser" / "Refresh"; `workspace.tab_proximity` "Autour de moi" / "Around me"; `proximity.voluntary_open_thread` "Ouvrir #proximity" / "Open #proximity".

R4. **Do not touch** DEBUG-only keys (decision 2), and do not touch keys added by V1 and V2 lanes unless they break the glossary.

R5. **Empty both jargon allowlists** (`"entries": []`). Both checkers then pass with zero jargon findings in release strings.

R6. A person who does not work in engineering reads the rewritten copy in both languages before merging. The pull request records who read it and what changed as a result.

**Glossary** (FR / EN; aligned with the web):

| Concept | FR | EN | Never |
|---|---|---|---|
| Workspace | Espace | Workspace | organisation (signed-in screens), serveur |
| Channel | Salon | Channel | canal, salle, room |
| Voice channel | Salon vocal | Voice channel | canal audio |
| Group of channels | Catégorie | Category | |
| Personal tab / identity screen | Vous / Profil | You / Profile | "Connexion active" |
| Proximity feature | Autour de moi | Around me | Proximity (FR), radar, pairs, balise |
| Sharing access | Inviter des personnes | Invite people | |
| Not available yet | Bientôt sur mobile (voice channels only) | Coming soon on mobile | non provisionné, dans cette version, aperçu local |

## 3. Out of scope

- The fallback language (p0-en-fallback, next).
- Layout changes beyond removing the elements in R1.
- DEBUG-only copy. The debug string tables are a Phase 1 item.

## 4. Files allowed

| iOS (`apps/ios/`) | Android (`apps/android/`) |
|---|---|
| `App/Resources/Localizable.xcstrings`, `App/Resources/InfoPlist.xcstrings`, `App/Info.plist` (only the English permission strings, which must equal the catalogue) | `app/src/main/res/values/strings.xml`, `values-en/strings.xml` |
| `App/SignedInView.swift`, `App/ChannelConversationView.swift`, `App/Proximity/ProximityVoluntaryCheckInView.swift`, `App/OrganisationEntryView.swift` (only to remove the R1 elements) | `…/session/SignedInScreen.kt`, `…/session/SessionController.kt`, `…/session/ChannelConversationScreen.kt`, `…/proximity/ProximityVoluntaryCheckInScreen.kt`, `…/entry/OrganisationEntryScreen.kt` (the same limit) |
| `scripts/ci/check-app-resources.py`, `.selftest.sh`, `jargon-allowlist.json` | `scripts/ci/check-app-resources.py`, `.selftest.sh`, `jargon-allowlist.json` |
| tests that assert removed or rewritten copy | tests that assert removed or rewritten copy |

## 5. Strings

All existing keys, as described in section 2. No new key.

## 6. Acceptance criteria

1. Both checkers pass with **empty** allowlists. That is the G0 criterion "jargon check green".
2. The dead-key rule passes, and its self-test proves it can fail.
3. A script attached to the pull request (not committed) recomputes the outcome tables of section 2.1 from the real diff. The numbers match, or each difference is explained.
4. For every rewritten concept, iOS and Android values are equal in each language, apart from platform names. The pull request includes the comparison.
5. The non-engineering reading of R6 is recorded.
6. Visual proof (README rule 7): one capture per main screen (entry, Channels, conversation, Around me, You) in French and in English, dark mode, plus large text for Channels. Snapshots are updated where they exist (wave V2 and later).

## 7. Tests to add

- Checker self-tests for the dead-key rule and the empty allowlist.
- Update the existing tests that assert copy, for example `testOnboardingAndShellCopyResolvesInBothLanguages` and the Wave5 tests, to the new keys and values.

## 8. Security notes

`PINNED_COPY` (`session.sign_out_hint`) stays as it is. Any change to it belongs to the security decision T3, in its own pull request.
