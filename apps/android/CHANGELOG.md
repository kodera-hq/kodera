# Changelog

## Unreleased

- Block a member from the actions of one of their channel messages, and see or unblock the people you blocked from the You tab. Their messages, reactions, direct message previews and invitations are hidden at once in that workspace, and come back when you unblock them.
- Decode and display due personal reminder notifications (`Notification.kind = "reminder"`, emitted by the server's personal-reminder dispatcher) in the notifications inbox with localized English and French copy while preserving forward-compatible skipping of unknown kinds.
- Add Multi-Spaces with a per-issuer Android Keystore-sealed OIDC account store (canonical-issuer AEAD AAD binding, atomic owner-only writes, one-time idempotent migration from single-issuer storage, and verified backup/transfer exclusions), deterministic Community-first Space Rail and compact workspace switcher, shared-realm and dedicated-realm hot-switching with inline re-auth, active-space-only sync, active-call leave guard before switching, scoped per-workspace sign-out preserving sibling spaces, and adaptive tablet 2-pane (`600dp`) / 3-pane (`840dp`) split-view layouts via Compose `BoxWithConstraints`.
- Add Camera V1 in ordinary voice channels with opt-in local camera publishing (front/back switch, always starting off and never carried across channels), adaptive video stage grid and spotlight/pinning, pinch-to-zoom for received screen shares, Android Picture-in-Picture with mute/leave actions, background/Data Saver video pause, and Android 14+ runtime camera foreground-service gating.
- Add Android mobile parity for server-computed workspace/channel capabilities, ordinary attachment preview/download/save/cancel and DM uploads, Direct Messages with a dedicated Messages tab (pending DM invitations accept/decline and member picker), in-conversation and local workspace message search, and production server-issued workspace and email invitations with incoming invite deep-link confirmation.
- Add feature-gated confidential channel device management, 8x4 security code verification with screenshot protection, local Ed25519 verification bundle checks, durable peer trust pinning, and rekey remediation on Android (disabled in release builds).
- Join ordinary voice channels directly from Channels with a persistent voice bar across tabs and open conversations, a call details sheet with live speakers and audio output switching (speaker, earpiece, Bluetooth, headset), pause-and-resume during phone calls, and fail-closed protection on confidential voice channels.
- Resolve active workspace message authors in memory so the Report message action appears in channel conversations for reportable members, while staying hidden when a sender cannot be verified.
- Read notifications from the You tab, load older updates, and mark one or all displayed notifications as read.
- Use clearer English and French labels to open Around Me, and proportional text for nearby names, badges, counts, and visibility durations.

- Give workspace search its own screen with post-submit format guidance, preserve the selected workspace across sign-in round-trips and clear it after signing in, reopen repeated workspace join links after Back, disable search until discovery is available, and offer up to five sanitized local recent workspaces verified again before sign-in.

- Keep incoming workspace links in the current app instance during sign-in, and avoid reopening old links from Recents. Show unsupported workspace sections clearly, keep notices below the status bar, and clear entry notices when starting sign-in.

- Keep signed-in navigation through rotation and clear it when signing out or changing workspace. Back dismisses message replies before leaving a conversation, and returns to Channels from Around me or You.
- Open verified channel and workspace invitation links after the workspace is ready. Links for another workspace show a notice and keep your current workspace.
- Accept shipped Web channel URLs and consume signed-out workspace invitation prefills once. Unsupported links and links to another workspace show dismissible notices that clear when navigating.

- Suppress the empty conversation placeholder while a connection or message access problem is shown. Clarify that Around me notes are visible only to workspace members currently visible there.

- Conversations keep your reading position, unread count, and open message actions through rotation. New posts are counted even when a failed send is pinned below them, and sending takes you to the latest message. Date labels update at midnight and when the time zone changes.
- Message actions and attachments reflect their availability. Replies to older posts keep their author header, TalkBack identifies continuation messages and their actions, and long channel topics leave room for the timeline at large text sizes.

- In channel conversations, long-press a message or tap its actions button to reply, react, copy text, or share. The composer groups reply and attachment previews above the input. While reading older messages, see how many have arrived and jump to the latest with one tap.

- Channel conversations now show local date separators, message times, and one author header for consecutive messages from the same person within five minutes. The channel header and timeline loading, empty, and retry states use shared Android controls.

- Keep the opening notice on schedule through rotation and announce slow workspace loading in TalkBack. Search Channels by category or channel name, preserve search and sheets through rotation, and keep the keyboard closed on tab return. Show workspace sign-out in destructive styling when the workspace is loaded, and apply Reduce Motion changes live in Around me.

- Refresh blocking and Around me screens with shared Android controls. Show a short notice when opening Kodera takes five seconds without shifting the opening screen. Keep the primary button styling while Around me prepares.

- Show workspace sign-out notices in Channels and give stacked banners space. TalkBack announces notices politely and reads archived channels as archived. Search clears focus when submitted, and unnamed workspaces use the default title.

- Browse a denser channel list, search by name, and keep sections collapsed per workspace. Open the workspace menu for Refresh, Around me, and workspace sign-out, or tap a voice channel to see what’s coming.

- The redesigned You tab brings your profile, preferences, and sign-out options together. In Appearance, preview and switch between Dark, Black, Light, and System instantly.

- Keep field and avatar names available to TalkBack, announce button loading in English and French, and distinguish selected controls and offline presence by shape. Apply the system's reduced-motion setting as it changes.

- Add accessible sheets and toast notifications, plus a debug preview of the Android UI kit.

- Add shared Android section headers, channel rows, and settings groups with layouts that adapt to larger text. Keep titles readable alongside long values, announce unread and disabled states in TalkBack, and point collapsed chevrons in the reading direction.

- Add shared Android avatars, presence and unread indicators, mention badges, banners, empty states, and loading placeholders. At large text sizes, banner actions move below the message, avatar initials fit their circles, and mention counts stay on one line. Loading placeholders pulse more slowly.

- Add shared Android buttons, text fields, monogram tiles, and cards.

- Add persistent Android theme preferences and shared mobile typography, elevation, motion, and icons.

- Reduce the Android release download size by shrinking code and resources.

- At large text sizes, keep the workspace name readable above Refresh in Channels and prevent the Around me nearby-people count badge from clipping; display unconfigured sign-in availability in neutral styling rather than an error banner.

- Use plain, consistent French and English across entry, channels, conversations and Around me; remove obsolete labels and refuse unreferenced catalogue keys.

- Return to your signed-in account when a retry finishes signing out of a different account.

- Keep your sign-in and saved message access when the app restarts to finish signing out of a different account. Wait for sign-out to finish saving its progress before keeping new message access. Use Retry to check whether messages have become available.

- Keep saved message access when the app restarts while another sign-out is still finishing. Pick up connection changes when messages reopen after an interruption.

- Finish an interrupted sign-out without affecting another sign-in. If the service changes where messages connect, open them using the current connection details.

- Explain that signing out of a shared sign-in covers all workspaces. Keep Retry visible while sign-out is finishing, and allow signing in again once this device has cleared the previous sign-in.

- Keep unfinished sign-outs visible with Retry on every screen, and allow signing out of a single workspace. Preserve offline cleanup across restarts without interrupting messages on routine connection changes.

- Finish offline sign-outs on reconnect and renew message access quietly while keeping the same device.

- Prepare messages that open without a second sign-in, with plain notices when messages are not available yet, when you no longer have access to a workspace, or when to try again in a moment, and an "Open messages" action. Once access to a workspace ends, every open channel says so at once, even a confidential one, and nothing offers to sign in again. A requested wait is kept even if the app restarts. Messages now open through this flow in this version.

- Switching workspaces now keeps you signed in to messaging in each one. After an update, opening your previous workspace moves its saved messaging sign-in into secure storage tied to this device, and it is never included in backups or device transfers.

- Explain workspace loading and access problems before showing tabs, keep the workspace visible during rechecks, and keep sign-out visible at large text sizes.
- Replace nearby-person actions with one entry for the available proximity channel, without opening an unrelated channel.
- Restart slow workspace checks immediately, clear previous workspace details when switching, and keep Profile and Around me steady during rechecks.

- Keep unsent messages available when reopening a channel during the same session, with Try again, Delete and clear connection guidance. Clear them when the session ends or changes.

- Keep the app dark on a phone set to light mode, from the launch window through every screen, with light status and navigation bar icons.

- Keep sign-out directly below the member card, move preview cards into development-only diagnostics, and remove the fixed Community channel list, audience badges and channel Invite buttons.

- Keep sign-in progress and Cancel visible when folding workspace search, preserve cleanup warnings, improve Cancel accessibility and light-mode progress contrast, and scroll search above the keyboard after expansion.

- Keep one sign-in indicator in the starting button, allow cancellation at every step without saving the cancelled attempt, and keep search feedback beside the field above the keyboard.

- Show Try again after an interrupted conversation sign-in during loading, sending or reacting.

- Refuse conversation sign-in before opening the browser when the app cannot safely receive its return. Keep Try again available after message, reaction and incoming-notification sign-in failures.

- Keep Android conversation sign-in separate from web sign-in, show interrupted sign-in after returning from the browser, and wait for Retry before opening sign-in again. End calls cleanly when sign-in cannot finish. Release conversation callbacks use the verified HTTPS `/espace/callback/android` link; local callbacks remain debug-only.

- Expose failed-message retry as an accessible button and keep it disabled until the channel can send again, so retries during connection loss stay available after recovery.

- Clear the conversation connection notice on recovery, keep sends and reactions from changing it, provide one retry control per failed message, and retry a failed conversation load on returning to the app. Align French conversation apostrophes with the shared copy.

- Align French and English conversation states, keep first-load errors in the timeline, disable the composer after a failed first load, and show send failures only on the affected message.

- Keep loaded conversations steady during connection interruptions with one status line, Retry and slower automatic retries. Return nearby threads and calls to Proximity, and clarify bilingual loading and channel guidance.

- Restore the native sign-in callback for conversations, return to channels with system Back, and return from Proximity to the previous tab without ending nearby presence. Failed message loads now show a clear error with Retry instead of an empty conversation.

- Enter Kodera Community or create a Community account in one tap, search another workspace by identifier, workspace address or work email, and use a three-tab signed-in shell (Channels, Proximity, Profile) whose live `#proximity` radar stays on across tabs and conversations.

- Add wire-compatible KVKB1 recovery-key and passphrase backup codecs, relay admission validation and cross-client refusal vectors, including UTF-8 BOM header rejection.

- Accept domainless Matrix room version 12 IDs alongside legacy IDs without changing their wire values.

- Discard out-of-range attachment metadata without dropping the surrounding message.

- Arrivals now precedes every channel across translated labels and category positions; workspace profile additions remain compatible.

- Preserve calls across overlapping UI and companion sync failures, and recover older call answers through bounded timeline backfill.

- Restore Matrix room security knowledge with a full sync after a temporary native call polling failure.

- Preserve native calls across temporary Matrix sync failures, recover limited timelines, and end expired rings before replacement.

- Monitor the native call's own room for answers and authority changes while another channel is selected.

- Revoke native call media from live conversation authority and security changes, and discard late cancellation wakes after revocation.

- End native calls when room authority is lost, fence retired media and audio ownership, and preserve active calls when duplicate wakes are refused.

- Resolve conversation security through the session workspace loader.

- Reject malformed incremental room state before plaintext sends.
- Block plaintext messages, edits, reactions and uploads until Core and Matrix room security are verified; show a bilingual secure-messaging notice.
- Join rooms before initial sync and limit sync to one room with a bounded 256 KiB response.
- Admit Ogg, WebM and MP4 voice-note attachments and register the explicit mobile push platform.

- Add `KoderaMobileFfiBridge`, `UuidV7Identifier`, `Kdv1SessionVaultCodec` (`RustSessionVault` persisted under `filesDir/session/rust-vault.bin` with Android Keystore AES-256-GCM bound to `(organisation_id, device_id)` AAD and verified byte-for-byte against `packages/kodera-rs/vectors/mobile-ffi-v1.txt`), `MatrixRoomClient`, `MatrixTimelineReducer`, `PushWakeupCoordinator`, and interactive `ChannelConversationScreen` (`LazyColumn` for active text and audio companion channels with multiline composer, `OpenDocument` attachments, haptic swipe-to-reply, single-grapheme emoji reactions, and native `ACTION_SEND` chooser via `StartActivityForResult`).

- Sync generated `@kodera/design-tokens` `0.8.0` bindings (`Dark` *Dark Precision* default theme and `Light` *Light Givre*), unify bundled sans font resources and `OFL-inter.txt` on `Inter`, and retire `Plus Jakarta Sans`.

- Load complete 500-channel workspaces with maximum-length UTF-8 topics within a bounded 4 MiB response.

- Align the community blueprint with server provisioning, including general discussion, member arrivals and the private repository activity room.

- Retain only the original owner/workspace receipt across a visible system permission dialog while stopping radios on focus loss; cancel it on stop, recreation or revalidation. Validate canonical event scope grammar before direct epoch MAC use. Expire prepared epoch material before a scan starts, bound peer/replay/RSSI state to 256 entries, and refuse self-beacons across both transports.

- Wire voluntary proximity into the signed-in workspace screen with explicit Android nearby permissions and authenticated workspace-scoped, current-epoch-only bootstrap. Export no workspace master key; stop and wipe at strict epoch expiry and require fresh authenticated bootstrap and consent to continue. Late permission/bootstrap results are fenced across owner, workspace, background and membership revalidation; sign-out/background wipes provisioning. Radio starts only after the member explicitly joins. Physical BLE/mDNS/QUIC interoperability remains unqualified.

- Rotate foreground proximity tokens across both transports with automatic session expiry and stale-timer fences. Advertise only the service UUID and exchange the token through bounded GATT reads; surface asynchronous radio failures. The adapter requires Android 12 or newer and Bluetooth connection permission, without legacy location permission. Physical interoperability and default app radio provisioning remain unqualified.

- Preserve consumed BLE duty across failed same-organisation provisioning, retire replaced scan windows before new radio operations, and keep an admitted call controllable when another push is refused. These paths are qualified with local fake adapters; device radio and native call qualification remain pending.

- Adopt the `ciel` (light) and `cielNuit` (dark) generated design-token palettes and frost glass panel materials (`CielGlassCard`, `CielBadgePill`, IBM Plex Mono bindings) across the entry, signed-in, voice/telecom, passkey, community and `#proximity` surfaces without modifying generated `KoderaTokens.kt`.
- Add the canonical three-category `community.kodera.io` workspace structure (`Community`, `Core Kodera`, `Design Partners`) with private-by-default internal room guards, federated Matrix partner badges (`Element`, `Tchap`, `Cinny`), universal Matrix invitation URI builder/parser (`matrix:r/...`, `matrix.to`, `#alias:domain`, `@localpart:domain`), `ChannelInviteCoordinator` and in-app clipboard `ChannelInviteSheet`.
- Add `PayloadFreePushEnvelope`, `CallSessionState` and `TelecomPushCoordinator` enforcing Core's payload-free `UnifiedPush` and `FCM` wakeup invariant (refusing any push payload carrying room titles, caller labels or message bodies) and driving deterministic `Idle -> WakeupPending -> Ringing -> Connecting -> Connected -> OnHold -> Ended/Rejected` `ConnectionService` transitions while keeping `AndroidManifest.xml` permissions and exported components unchanged.
- Add universal ES256 (`P-256`, COSE alg `-7`) WebAuthn / Android `CredentialManager` `PasskeyDeviceBinding` and `PasskeySessionCoordinator` with zero AAGUID lock-in (supporting hardware FIDO2 keys `0x05`, Android Keystore biometrics / Google Password Manager `0x0D`/`0x1D`, and self-hosted Vaultwarden / Bitwarden `"Citadel"` passkeys `0x0D`/`0x1D` while enforcing WebAuthn Level 3 `BS=1, BE=0` `0x15` rejection, RP ID hash, origin fence, low-S signatures and non-zero counter monotonicity).
- Add `ProximityBeaconV2` (`KP\x02` 27-byte rotating ephemeral beacon held byte-for-byte to `packages/kodera-rs/vectors/proximity-beacon-v2.txt`), HKDF-SHA256 / HMAC-SHA256 derivation, bounded per-window replay cache, `ProximityDutyCycleBudget` and `ProximityV2CheckInController` with explicit foreground opt-in consent and strict separation between online Matrix room relays and local BLE radio frames.
- Refresh native design tokens from the monorepo source and align local document bounds across clients.
- Rename the `#urgence` channel to `#proximity` (translated in the French catalogue) in code and copy, and state on its card that it is not an emergency service. The frame v1 wire bytes are unchanged and now held to vectors shared with the Rust core.
- Show check-ins under a pseudonymous handle, picked by the member or derived from the sender key inside the organisation, never a name; equal handles in a roster carry a key fingerprint.
- Remove the Open the Console action: the app is a companion and links to no page outside sign-in. The resource check now refuses commercial wording, prices, billing providers, billing addresses and any page opened from app code.

Status: Kodera for Android is in development; no store release is recorded here.

## Unreleased

- Keep unfinished sign-outs visible with Retry on every screen, and allow signing out of a single workspace. Preserve offline cleanup across restarts without interrupting messages on routine connection changes.

### Fixed

- Verify and sign emergency frames on Android 8 to 12, whose platform provider has no Ed25519: the platform provider is used where it has Ed25519 and a bundled BouncyCastle lightweight implementation otherwise, with the same RFC 8032 bytes either way.

- Reject nil entity identifiers before session or network admission, bound voice/Docs scope metadata and rendered names/titles as valid scalar UTF-8, and retain only validated bounded snapshots of caller-supplied rosters and pad lists. Fence disposed or replaced emergency-card actions by their current organisation while preserving the signed wire protocol; align the bilingual around-me antenna heading above the workspace channels.

### Native calls

- Add opaque, expiring call wakes and bounded ring cancellation history shared with the native core. Answering on another device stops ringing without a missed-call indicator.
- Add session-owned system call adapters, audio ownership and network handoff hooks, and authenticated audio-channel companion timeline integration. Provider registration, media SDK provisioning and device qualification remain deployment work.

### Added

- Scoped local theme sharing, profile and permission simulation, and bounded Markdown drafts with bilingual preferences controls. Canonical pure-black monogram, three theme modes and four curated palettes are previewed locally; the default app supplies no fabricated member or document.

- Scoped local channel polls with bounded validated options, deterministic single/multi-choice preview voting, closed-poll refusal, stale-context fencing and bilingual accessible controls. The default app has no poll service, remote votes or persisted result.

- Scoped native sound preferences and bilingual preview controls with strict pack identifiers, explicit mute, volume and call-ducking policy. All output values are local estimates; no sound engine, hardware output, storage or media connection is added.

- Read-only bilingual Docs workspace card and scoped local metadata controller with strict HTTPS URL admission, bounded sorted pad lists and stale-preview refusal. No Docs API, navigation, document creation or authenticated collaboration is provisioned.

- Bilingual voice control dock and organisation/channel-scoped local preview controller with bounded participant indicators, deafen-implies-mute behavior and stale-callback refusal. The default dock explicitly has no live transport, microphone capture or remote audio; leaving, stopping and switching scope clear preview state.

- Signed emergency-frame v1 codec and rotating organisation beacon, a bounded transport-independent relay controller, and a bilingual #urgence check-in card. Provisioned callers can queue verified local check-ins; the default app explicitly remains unprovisioned, without a radio adapter or delivery claim.

- Read-only organisation channels on the signed-in screen: ordered categories and text/audio channel metadata with pending, linked or failed room labels, without channel, call or initialisation actions. Membership is revalidated before each signed-in foreground read and explicit retry. Previous metadata clears on revalidation, background and session end; late answers are bound to their session generation, read, organisation and requester. Sign-out and refusal retry precede long metadata. Keyboard, TalkBack, large-font and device qualification remain separate from host tests.

- Native organisation-entry screen, domain models and anonymous discovery client, built with a plain Gradle build and wrapper and tested in CI.
- Organisation discovery follows Core's `discoverRealm` contract (`contracts/v0.26.0`): lookups by slug or email, every documented problem as its own outcome (403 `forbidden` included), and entry states for "no organisation found", "try again later" after a quota answer, a connection problem, and several matching organisations.
- Sign-in with AppAuth: authorization code with PKCE S256 in a Custom Tab, against an issuer admitted from protected build configuration, with RFC 9207 `iss` required when the provider advertises it; the session is sealed with an Android Keystore AES-GCM key and kept out of backup and device transfer. `offline_access` is requested only when the build sets `kodera.offlineAccess=true`.
- One session owner per process: a cold start, offline included, opens the signed-in screen at once and refreshes behind it; a session that ends anywhere returns to sign-in and raises a "session ended" signal.
- The "session ended" signal is told once per ended session, at the wipe, with the ended session's identity and why it ended (explicit sign-out, refused refresh, Core's second 401, a replaced session, an unusable stored copy, or a rotated grant the store cannot keep), as on iOS. It is no longer told after every wipe, nor after the call that ended the session returns; a session a sign-in replaces is reported before the browser opens, and the signed-in screen leaves it to that sign-in.
- "Sign-in interrupted, try again" when the browser step outlives the app's process, and progress while the session is restored.
- A Cancel action while signing in. A sign-in no Activity can finish is cancelled as interrupted, and the browser step is cancelled after 10 minutes without an answer.
- Only an explicit sign-out revokes the refresh token. A replaced session, a failed or cancelled sign-in, a late rotation and Core refusing a fresh token wipe the session on this device and revoke nothing, since Keycloak's revocation ends the member's sessions for this client on every device.
- Signed-in screen showing the member's name and organisation from Core's `/api/v1/me`, with "Core unavailable" and "no access" states, and sign-out (refresh token revoked, session wiped).
- A local Keycloak (`dev/keycloak/`) with the `kodera-dev` realm and the `kodera-android` client, for development only.

### Changed

- Bind accepted sign-in/restore, launch refresh and Core requests to one service-issued owner receipt. Delayed old requests cannot borrow a replacement grant, publish its old results or end the replacement session, even when their public issuer and realm match. Already-admitted exchanges may finish with their original token; provider/device and Release App composition qualification remain separate.

- After a failed session wipe, the same sign-in service retries cleanup and refuses restore/resume for that call, without another session-ended signal. Normal cold restore and new interactive sign-in remain available; retained key/file material can still be restored by a new service instance.
- Core's 403 on `/me` is no longer a dead end: one "no organisation yet" message covers an owner still to finish setup and anyone without an active membership, with **Open the Console** (the browser at the `kodera.consoleOrigin` Gradle property, HTTPS only in release builds, hidden when unset) and sign-out.
- The "no organisation yet" state has a way back after the Console: **Check again**, and `/me` is fetched again when the app returns to the foreground, so an owner who finished their claim reaches the signed-in screen without signing out. Never while a fetch is in flight, and never in a loop.
- The Console opens in the browser AppAuth selects for sign-in (the intent names its package), with the plain intent only when no browser is found, and a short message when nothing can open it.
- Deployment values (Core origin, issuer origins, client ID, offline access) come from Gradle properties compiled into `BuildConfig`; the committed build stays unconfigured. CI also builds the unsigned release variant.
- A discovered issuer goes through `IssuerAdmission.admit`, the check sign-in runs, so one outside the configured origins refuses the answer before any sign-in is offered.
- Progress spinners use `accentInk` (at least 3:1 on every surface) and are silent to TalkBack next to their text.
- The interrupted-sign-in notice no longer shows while a sign-in is in flight, and clears on a successful sign-in.
- The dev realm grants `dev.member` the `offline_access` role and maps it into both native clients, so a build with `kodera.offlineAccess=true` signs in.
- A sign-in started while a sign-out still waits for a refresh revokes the old session itself before the browser opens, so that sign-out is no longer lost; and a sign-in waits for a sign-out's revocation still in flight, so it cannot end the new session.
- Every Core request is bound to the configured Core origin: Core clients name only a path, a path that could leave the origin is refused before any token is fetched, and one requester (one OkHttp client and pool) serves the whole session and is closed when it ends.

- Replace the inherited project-template presentation with Kodera's current product scope and native platform direction.
- Separate default-branch content, the proposed native foundation and the authentication/device work still in progress.
- Remove unused project-generation, web-hosting and cross-platform build scaffolding; use native contribution, review and release guidance.

### Removed

- The hand-rolled PKCE, authorization request and callback primitives, the launch-attempt owner and the external dispatcher, replaced by AppAuth.
