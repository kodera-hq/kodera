# Changelog

## Unreleased

- Block a workspace member from the actions of one of their channel messages. Their messages, quotes of them, search results, and conversation previews are hidden once the block is confirmed, and come back when you unblock them from You, under Blocked users.
- Decode and display due personal reminder notifications (`Notification.kind = "reminder"`, emitted by the server's personal-reminder dispatcher) in the notifications inbox with localized English and French copy while preserving forward-compatible skipping of unknown kinds.
- Add Camera V1 to ordinary voice channels with opt-in local camera publishing (always starting off, never carried across rooms, reconnects, or backgrounding), front/back camera switching, adaptive video stage layouts (1/2/4/6-tile grid, spotlight/pin, receive-only screen share with 1x–4x pinch-to-zoom), Picture-in-Picture for active remote video, CallKit video call updates, and localized camera permission prompts.
- Add workspace and channel capability controls (`can_invite`, `can_create_channel`, `can_manage_workspace`, and workspace flags), ordinary attachment download/preview/export with integrity verification and in-flight upload cancellation, the new Messages tab for direct conversations and pending direct invitations with a real workspace member picker, client-side in-conversation and workspace search over ordinary messages, and production workspace/channel/email invitations with fragment-only incoming invite handling and cross-account isolation on sign-out.
- Add confidential device management, key-renewal recovery, local Ed25519 verification bundle checks, 8×4 security code verification sheets, and a durable scoped trust store wiped on sign-out, account deletion, and self-device revocation (gated behind `DEBUG` and `KODERA_E2EE_RELAY_ENABLED`).
- Join ordinary voice channels directly from the channel list with a persistent call bar that stays connected while you browse channels, switch tabs, or background the app, with mute, audio output selection (speakerphone by default unless a headset or Bluetooth device is connected), automatic phone-call hold, and fail-closed protection keeping confidential voice channels blocked with guidance.
- Message actions now offer Report message / Signaler ce message for verified workspace members, keeping reporting hidden for your own, redacted, or unverified senders.
- View mentions, invitations, safety updates, and document notifications from You, and mark them as read individually or together.
- Around me uses a plain-language open-channel label in English and French and proportional text for nearby handles, badges, counts, and duration choices.

- Welcome now opens a dedicated workspace search screen with an inline clear action, post-submit format guidance kept visible above the keyboard, locked back navigation while a workspace sign-in is in flight, pending join-link handling, and local recent workspaces verified again before sign-in.

- Channels now open with back navigation, including a swipe to return. Leaving a channel or changing accounts or workspaces clears its navigation and stops its updates.
- Incoming workspace links route through the navigation shell once signed in and ready, and unsupported mobile or other-workspace links show a dismissible notice.
- Around me clears names and notes when members leave its roster and explains who can see a presence note.
- Channels stay closed until workspace setup is ready. Ended message access offers no retry controls, and workspace sign-out notices clear when a session ends or changes.

- New messages count toward the jump badge even when a failed send is the last row. Sending returns you to the latest message, and an interrupted jump keeps the badge available.
- Replies with missing parents start their own groups. Reply and reaction controls follow message availability, and reactions also follow channel write access.
- The conversation composer has a larger tap target and clearer disabled styling. Long topics leave more room for messages at accessibility text sizes, and VoiceOver reads grouped messages and their actions with the sender’s name.

- The conversation composer has new attachment and send controls. Long-press a message or tap its actions button to reply, react, copy text, or share. While reading older messages, you can see how many have arrived and jump to the latest message.

- Conversations now group nearby messages by author and day, show timestamps beside author names, and use a header that adapts to larger text. Loading, empty, and retry states have distinct layouts.

- Switching Appearance to System restores the device appearance in open sheets.

- Workspace menus and voice previews now follow your appearance setting, text channels become available when workspace setup is ready, and Around me has larger duration buttons and clearer VoiceOver labels.

- Refresh workspace loading and Around me with shared controls and more room for nearby people’s details at accessibility text sizes. Launch restore follows the selected appearance and shows a notice after five seconds that VoiceOver reads once.

- Browse a denser channel list with search, collapsible categories, a workspace menu, and a preview for voice channels coming to mobile.
- Give Channels more space at accessibility text sizes and let the voice preview expand to full height. VoiceOver reads workspace setup and sign-out warnings and identifies archived channels. Returning to Channels keeps search open without reopening the keyboard.

- Refresh the You screen with a member card, workspace and account actions, and a live Appearance picker for Dark, Black, Light, and System.

- Harden the Phase 1 iOS UI kit with improved VoiceOver feedback, Reduce Motion support, and better channel and settings row layout at accessibility text sizes (#462).

- Complete Phase 1 iOS UI kit with `KSheetContainer` / `kSheetChrome`, `KToast`, and the `#if DEBUG` `KitGalleryView` reachable from Developer Diagnostics across Dark, Black (OLED), and Light themes.

- Add Phase 1 list and settings UI kit primitives (`KSectionHeader`, `KChannelRow`, `KListGroup`, `KListDivider`, and `KSettingsRow`) bound to the mobile row and hairline tokens across Dark, Black, and Light themes with AX3 reflow.

- Add Phase 1 identity and feedback UI kit primitives (`KAvatar` with Web-identical `memberTone` hashing, `KPresenceDot`, `KUnreadDot`, `KMentionBadge`, `KBanner`, `KEmptyState`, and Reduce-Motion-aware `KSkeleton`).

- Add Phase 1 base UI kit controls (`KButton`, `KIconButton`, `KTextField`, `KMarkTile`, and `KCard`) bound to the `0.9.0` design tokens and `kodera` environment theme.

- Add Phase 1 UI foundations: persisted theme preference (dark, black, light, system) injected through the `kodera` environment theme, the semantic `KIcon` registry and hit-target helper, and mobile typography styles bound to generated design tokens.

- At accessibility text sizes, keep the Kodera Community card heading, Around me headers, and visibility duration choices readable without mid-word breaks or truncation.

- The app speaks the member's language instead of the engineers': French and English copy now says "Salons" / "Channels", "Espace" / "Workspace", "Autour de moi" / "Around me" and "Vous" / "You" everywhere, and no longer shows words such as Matrix, BLE, LAN, peers, room or token. The channel list drops the "Tap an active channel…" line, the "Open" label (the whole row opens the channel), "Text channel" under every channel, "Room linked" and the "Organisation information updated." status; a voice channel still says "Voice channel". A conversation no longer shows the companion-audio badge. Around me no longer shows the "Ready" badge or the "BLE" and "Workspace" badges on each person; "Same network" stays. The Bluetooth and local network permission prompts explain the feature in plain words. Unused copy was removed from the catalogue, and the resource check now refuses any catalogue key that no code uses and any technical word in member copy, with no exception left in its allowlist.

- Automatic messaging sign-in now stops retrying promptly when the server alternates temporary errors, and keeps the fallback sign-out credential in memory if secure storage refuses a write before sign-out.

- If a workspace stops offering messaging while the app reconnects, the app stops pending sign-in, sign-out requests from that attempt, and channel updates for that connection.

- Signing out of a workspace also works when your other workspace has no messaging. If signing out is interrupted while another sign-in is starting, the app remembers to finish the earlier sign-out.

- Sign out of one workspace or all workspaces. When workspaces share a sign-in, the app explains that the option signs you out of all workspaces. You can sign out of a workspace offline when the app can confirm it has a separate sign-in. The app closes it immediately and finishes signing out when you reconnect. An interrupted sign-out resumes the next time you open the app. You can also retry from the sign-in or workspace screen.

- Messages connect as soon as a workspace that offers automatic sign-in opens. The app keeps that connection current in the background. A damaged or unreadable saved sign-in keeps messages closed with a Try again prompt. A channel that cannot load says "You no longer have access to this workspace", "Messages are not available yet" or "Try again in a moment" (French and English). Where a sign-in page can stand in, the app shows "Open messages", also on a channel that was already open, and opens that page only when you tap it, never by itself. VoiceOver reads the same message that is shown. Losing access to one workspace's messages stops its automatic updates until you tap Try again, ends a call in that workspace and turns off its microphone, leaves your other workspaces signed in and never signs you out of Kodera. A call also ends, with its microphone off, when its messages can only reconnect after you tap "Open messages". An unexpected answer from the workspace never opens the sign-in page. While the app cannot read or save its record of the workspaces that ended your access, it keeps messages closed rather than risk reusing a removed sign-in. A messages sign-in page opened for one workspace is no longer closed by another workspace's sign-in page that ended just before it.

- Switching workspaces now keeps you signed in to messaging in each one. After an update, opening your previous workspace moves its saved messaging sign-in into secure storage tied to this device.

- Trying again during a slow workspace load now starts a fresh attempt. Channel refresh recovers after a temporary failure, loading indicators restart when returning to the app, and spoken updates explain longer waits.

- Workspace loading and setup now have a full-screen explanation with Sign out always visible. Returning to the app keeps the channel list in place while access is checked again. Around me offers one shared #proximity action only when that channel exists; people no longer have misleading message or call buttons.

- The app now uses the dark theme even when the phone is set to light mode, including tabs and presented sheets.
- A message that could not be sent is no longer lost when you leave its channel. It stays on its own row, marked "Not sent", with "Try again" and "Delete" buttons, and comes back at the end of the channel, in the order written and with its reply and attachments, after opening another channel, switching tabs or leaving the app and coming back. It stays below messages that arrive after it, and "Try again" moves it to the end. A message that reached the channel after all is shown as sent, never as "Not sent". "Try again" sends it once the channel works again; when it cannot work, the row says why: "Try again when you’re back online." when the connection is lost, or "This message can’t be sent here any more. You can delete it." when the channel no longer accepts it or is no longer the one it was written in. "Delete" removes it at once (VoiceOver says "Unsent message deleted."). VoiceOver reads the row as one item, with the message it replies to and "Not sent", and offers both actions. Unsent messages are kept in memory only, for the signed-in session: they are gone after signing out, whenever the session ends or changes, and when the app is closed, and nothing is sent later on its own.
- Signing in shows one indicator, "Signing in…", inside the button that was tapped, with "Cancel sign-in" right under it at every step, from finding Kodera Community to opening the sign-in page and finishing it. Cancel closes the sign-in page if it is open, never opens it afterwards, and keeps nothing from the cancelled attempt; the screen then says "Sign-in cancelled." and the buttons come back once the attempt has stopped. While signing in, the workspace search is paused and its field cannot be changed, so the busy button and "Cancel sign-in" stay in place, even after switching to another app and back. The entry screen has one message area under its buttons, cleared when a new attempt starts, and a search's result now sits right under the field. Opening "Join another workspace" focuses the field and keeps it and its Search button above the keyboard.
- The busy "Signing in…" button stays readable in light and dark mode: its label and spinner are dark on light grey in light mode and light on dark grey in dark mode. At the largest text sizes, Search and Clear sit one above the other so "Search" is never cut in the middle of the word, the start buttons put their icon above the label, and the Kodera Community picture stays inside its tile.
- The You tab now shows your name and organisation, then Sign out, which is visible without scrolling. The preview cards (calls, passkeys, documents, sounds, polls, preferences) left it; development builds keep them on a separate "Developer diagnostics" screen. The second, built-in channel list and its Invite buttons are gone for every organisation, and the real channel list no longer adds audience lines, partner badges or Invite buttons: it shows each category under the name your organisation gave it.
- Fix channels that never loaded for a new member: a system alert or the sign-in sheet over the app no longer cancels the first channel sign-in, and leaving the app while it is open lets it finish. Only moving to the background stops live updates, and coming back resumes them. A channel that cannot be loaded now says "Couldn't load messages." with "Try again" (announced to VoiceOver, which keeps its focus on the loading state after the tap) instead of showing an empty channel, and the composer stays closed until the channel has loaded. Only one load runs at a time, so repeated taps no longer start a second sign-in.
- When a loaded channel loses its connection, its messages stay on screen under a single "Connection lost. Retrying…" line; updates retry with a growing pause (up to one minute) and never open the sign-in sheet on their own, which now happens only when the member taps refresh or comes back to the app. A message that could not be sent says "Not sent. Tap to retry." on its own row instead of changing the channel status, and the status no longer claims that unsent messages are queued.
- Filling a gap in a channel's messages during an automatic update no longer opens the sign-in sheet either: when the session cannot be renewed silently, the channel shows "Connection lost. Retrying…". While that line is shown, a message's "Tap to retry" is disabled instead of doing nothing. After "Try again", VoiceOver focus moves to the loading, failed or empty channel state that replaces the button.

- Add one-tap `community.kodera.io` sign-in and OIDC `prompt=create` account registration alongside collapsible workspace discovery, wire Core `#proximity` check-in, peer resolution, nearby discovery, and presence departure with tolerant radio degradation, add the reduced-motion-safe radar check-in view, and organize `SignedInView` into `Salons`, `Proximity`, and `Profil` tabs.

- Add wire-compatible KVKB1 recovery-key and passphrase backup codecs, relay admission validation and cross-client refusal vectors, including UTF-8 BOM header rejection. Preserve the capsule-bounds error for authenticated oversized plaintext.

- Return a typed error when a Matrix sync filter cannot be serialized.

- Accept domainless Matrix room version 12 IDs alongside legacy IDs without changing their wire values.

- Arrivals now precedes every channel across translated labels and category positions; workspace profile additions remain compatible.

- Preserve calls across overlapping UI and companion sync failures, and recover older call answers through bounded timeline backfill.

- Restore Matrix room security knowledge with a full sync after a temporary native call polling failure.

- Preserve native calls across temporary Matrix sync failures, recover limited timelines, and end expired rings before replacement.

- Monitor the native call's own room for answers and authority changes while another channel is selected.

- Revoke native call media from live conversation authority and security changes, and discard late cancellation wakes after revocation.

- End native calls when room authority is lost, fence retired media and audio ownership, and preserve active calls when duplicate wakes are refused.

- Resolve conversation security through the session workspace loader.

- Clear conversation drafts and attachment retries after definitive workspace access loss.
- Reject malformed incremental room state before plaintext sends.
- Block plaintext messages, edits, reactions and uploads until Core and Matrix room security are verified; show a bilingual secure-messaging notice.
- Join rooms before initial sync and limit sync to one room with a bounded 256 KiB response.
- Admit Ogg, WebM and MP4 voice-note attachments and register the explicit mobile push platform.
- Preserve unsent conversation drafts, attachments and retries across temporary backgrounding and revalidation.

- Add `KoderaMobileFfiBridge`, `UuidV7Identifier`, `Kdv1SessionVaultCodec` (`KeychainSessionVault` bound to `(organisation_id, device_id)` AAD and verified byte-for-byte against `packages/kodera-rs/vectors/mobile-ffi-v1.txt`), `MatrixRoomClient`, `MatrixTimelineReducer`, `PushWakeupCoordinator`, and interactive `ChannelConversationView` (`LazyVStack` for active text and audio companion channels with multiline composer, `PhotosPicker` attachments, haptic swipe-to-reply, single-grapheme emoji reactions, and `ShareLink` share sheet).

- Sync generated `@kodera/design-tokens` `0.8.0` bindings (`dark` *Dark Precision* default palette and `light` *Light Givre*), unify bundled sans font assets and `OFL-inter.txt` on `Inter`, and retire `Plus Jakarta Sans`.

- Load complete 500-channel workspaces with maximum-length UTF-8 topics within a bounded 4 MiB response.

- Align the community blueprint with server provisioning, including general discussion, member arrivals and the private repository activity room.

- Declare the three approved associated domains and bind the app entitlement file to the public signing team. Refuse domain, capability, entitlement-path and team drift in resource checks. Signed-device Universal Links and inbound link handling remain unqualified; no push entitlement or background mode is added.

- Expire prepared proximity capabilities at their lease deadline even before scanning starts, and reject noncanonical event scopes. Bound peer tracking without evicting replay receipts, and exclude this device’s own beacons.

- Wire explicit foreground proximity consent to authenticated workspace provisioning and localized Bluetooth/local-network permission descriptions. Retain only a current-epoch MAC lease, stop and wipe at its boundary, and authenticate any renewal without extending consent. Read the bounded token characteristic through GATT rather than expecting unsupported advertisement service data. Physical interoperability, authenticated QUIC and live-service acceptance remain unqualified.

- Align `PasskeyDeviceBinding` with `kodera-rs` `PasskeyBackupPolicy` and Android WebAuthn Level 3 flags so hardware security keys (`0x05`), backup-eligible passkeys (`0x0D`) and synced keychain or software vault passkeys (`0x1D`) verify under `.universal` while still rejecting invalid `0x15` (`BS=1, BE=0`), missing `UP`/`UV`, `AT`/`ED` and reserved bits, with opt-in `.strictNonBackupable`.
- Adopt the `ciel` (light) and `cielNuit` (dark) generated design-token palettes across the entry, signed-in, call, passkey, community and `#proximity` surfaces.
- Add the canonical three-category `community.kodera.io` workspace structure (`Community`, `Core Kodera`, `Design Partners`) with localized FR/EN audience subtitles, federated partner badges, universal Matrix invitation URI builder/parser (`matrix.to`, `matrix:` URIs, `#alias:domain`, `@user:domain`), `ChannelInviteCoordinator` and clipboard-only `ChannelInviteSheet`.
- Add `PayloadFreePushEnvelope`, `CallSessionState` and `CallKitPushCoordinator` enforcing Core's payload-free VoIP push invariant and deterministic `idle -> ringing -> connecting -> active -> muted/held -> ended/failed` transitions without adding unqualified background modes to `Info.plist`.
- Add `PasskeyDeviceBinding` and `ASAuthorizationPlatformPublicKeyCredential` assertion bridging in `KoderaAuth` aligned with `kodera-rs` `passkey_binding` (strict `clientDataJSON`, ES256 UP+UV `0x05` flags, monotonic counter and bounded challenge expiry), plus `ProximityBeaconV2` vector-verified codecs, duty-cycle/battery bounds and foreground opt-in consent separating online Matrix room relays from local BLE radio check-ins.
- Refresh native design tokens from the monorepo source and align local document bounds across clients.
- Rename the `#urgence` channel to `#proximity` (translated in the French catalogue) in code and copy, and state on its card that it is not an emergency service. The frame v1 wire bytes are unchanged and now held to vectors shared with the Rust core.
- Show check-ins under a pseudonymous handle, picked by the member or derived from the sender key inside the organisation, never a name; equal handles in a roster carry a key fingerprint.
- Remove the Open the Console action: the app is a companion and links to no page outside sign-in. The resource check now refuses commercial wording, prices, billing providers, billing addresses and any page opened from app code.

Status: Kodera for iOS is in development; no store release is recorded here.

## Unreleased

### Native calls

- Add opaque, expiring call wakes and bounded ring cancellation history shared with the native core. Answering on another device stops ringing without a missed-call indicator.
- Add session-owned system call adapters, audio ownership and network handoff hooks, and authenticated audio-channel companion timeline integration. Provider registration, media SDK provisioning and device qualification remain deployment work.

### Added

- Explicit local workspace studio for validated shareable themes, profile/rank policy arithmetic and bounded Markdown drafts with escaped export. A current text-channel scope and explicit preview activation are required; no remote authority, collaboration or persistence is provided.

- Organisation/text-channel-scoped single/multiple-choice poll preview with bounded immutable option projections, one local voter, closed-poll mutation refusal, fenced callbacks and a translated token-based card. The app loads no poll and submits or saves no votes.

- Organisation-scoped local sound preferences with strict native pack identifiers, explicit mute and call-ducking policy, stale-context refusal and a bilingual token-styled card. The current app leaves controls unavailable and produces no audio or persisted preferences.

- Scoped Docs metadata preview state and stale-callback coordinator with strict public HTTPS URL policy and a bilingual read-only signed-in card. The default app remains unprovisioned and loads, edits and opens no documents.

- Organisation/channel-scoped voice call preview reducer with bounded participant metadata, mute/deafen invariants and stale-callback fences. The signed-in audio card explicitly reports unavailable live transport and disables controls; no microphone, remote audio or provider connection is created.

- Dependency-free emergency v1 frame/beacon codecs, Apple-platform Ed25519 signing/verification, and a bounded, organisation-provisioned relay coordinator seam. The signed-in screen can prepare an explicitly local-only check-in draft. Radio transport, trusted provisioning, peer delivery, physical-device qualification and emergency reliability are not implemented or claimed.

- Inline read-only organisation channels with ordered category/text/audio/room metadata, explicit retry and sign-out ahead of long lists. Foreground entry revalidates `/me`; old data cannot overwrite a new read or session. A late same-session failed-wipe result upgrades an ordinary end exactly once, preserving the existing next-launch wipe warning; a genuinely newer session excludes old effects. No channel, call, initialisation or provider action. Device accessibility/lifecycle qualification remains separate from host tests and unsigned builds.

- Native organisation-entry screen with anonymous discovery, in French and English, using the Kodera design tokens and fonts.
- Organisation discovery follows Core's `discoverRealm` contract (`contracts/v0.26.0`): lookups by slug or email, every documented problem as its own outcome (403 `forbidden` included), and entry states for "no organisation found", "try again later" after a quota answer, a connection problem, and several matching organisations.
- Sign-in with AppAuth: authorization code with PKCE S256 in a non-ephemeral system browser session, against an issuer admitted from protected build configuration; the session is kept in the Keychain on this device only.
- Signed-in screen showing the member's name and organisation from Core's `/api/v1/me`, with a "Core unavailable" state and sign-out (refresh token revoked, Keychain wiped).
- A local Keycloak (`dev/keycloak/`) with the `kodera-dev` realm and the `kodera-ios` and `kodera-android` clients, for development only, on both loopback address families.
- A session that resumes silently at launch, and returns to sign-in when the provider refuses the refresh; offline sessions (`offline_access`) behind the `KODERA_OFFLINE_ACCESS` build setting, off by default.
- "No access to this organisation" when Core answers 403, without a retry.
- The first launch after a reinstall wipes the session a previous install left in the Keychain.
- A progress indicator while the session resumes at launch.
- A sign-out or refused refresh whose Keychain wipe fails says so, and the next launch wipes the item before restoring anything.
- A sign-in that could not delete the session it replaced, and then did not complete, says so, and the next launch wipes the item before restoring anything.
- Bundle ID `io.kodera.app` and OAuth redirect URI `io.kodera.app:/oauth2redirect`.

### Changed

- Align the local around-me heading with its antenna mark and clear preparation sheets/drafts when their loaded organisation changes. Voice and Docs channel scope identity now preserves exact UTF-8 bytes so equivalent Unicode spellings cannot hide a channel transition. Native entity/session boundaries reject nil UUIDs while bounded format validation stays allocation-free; voice roster deduplication and row keys retain the same exact-byte identity.

- Authorised Core responses now stop accumulation at the existing 65,536-byte limit and request cancellation on overflow, including responses without a trustworthy declared length. The bound covers owned logical body bytes; it does not establish process-memory or physical-device limits.

- Core's 403 on `/me` is no longer a dead end: one "no organisation yet" message covers an owner still to finish setup and anyone without an active membership, with **Open the Console** (the system browser at the `KODERA_CONSOLE_ORIGIN` build setting, HTTPS only in Release, hidden when unset) and sign-out.
- The "no organisation yet" state has a way back after the Console: **Check again**, and `/me` is fetched again when the app returns to the foreground, so an owner who finished their claim reaches the signed-in screen without signing out. Never while a fetch is in flight, and never in a loop.
- The deployment reading moved into KoderaAuth (`AppConfiguration.read`), with the build's loopback policy passed in, so host tests prove the Console origin is checked with it.
- Deployment values (Core origin, issuer origins, client ID) come from build settings substituted into Info.plist; the committed configuration stays empty.
- A discovered issuer goes through `IssuerAdmission.admit`, the check sign-in runs, so one outside the configured origins refuses the answer before any sign-in is offered.
- The signed-in title reads "Connexion active" / "Signed in"; Retry and Cancel use a text colour that meets 4.5:1 in every palette.
- A refresh that fails for a transient reason (malformed or captive-portal response, clock skew, `temporarily_unavailable`) keeps the session instead of signing out.
- Only an explicit sign-out revokes the session at the identity provider, which ends it on every device. A sign-in that replaces a held session, a failed sign-in, a grant for another issuer and Core's second 401 now drop the tokens on this device only (a replaced session before the browser opens), so they no longer sign the member out elsewhere.
- A sign-in started while a sign-out still waits for a refresh revokes the old session itself before the browser opens, so that sign-out is no longer lost; and a sign-in waits for a sign-out's revocation still in flight, so it cannot end the new session.
- Core's second 401 ends only the session that served the refused token, so a late one no longer signs out a session that replaced it.
- A sign-in waits at most 15 seconds for a sign-out's revocation still in flight before the browser opens, as on Android.
- Every Core request is bound to the configured Core origin: Core clients name only a path, a path that could leave the origin is refused before any token is fetched, and one requester serves the whole session.
- Leaving a session invalidates its Core requester: from then on it asks for no token and sends no request. A request already in flight stops at its next check (before the forced refresh, before each send, and before a local session end); a request already sent is not cancelled.
- The sign-in service reports a session it ends to registered listeners, once, with the ended session's identity and why it ended (explicit sign-out, refused refresh, Core's second 401, a replaced session, an unusable stored copy, or a rotated grant the Keychain cannot keep), so features that keep data derived from it can erase that session's data and tell an explicit sign-out from every other end.

- Replace the inherited project-template presentation with Kodera's current product scope and native platform direction.
- Separate default-branch content, the proposed native foundation and the authentication/device work still in progress.

### Removed

- The hand-rolled PKCE request builder, callback parser, transaction store and browser bridge, replaced by AppAuth; KoderaDomain no longer depends on swift-crypto.
- Remove unused project-generation, web-hosting and cross-platform build scaffolding; use native contribution, review and release guidance.
