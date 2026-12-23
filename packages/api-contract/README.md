# `@kodera/api-contract`

Canonical OpenAPI specifications shared across `apps/server`, `apps/web`, `apps/desktop`, `apps/ios`, and `apps/android`.

Status: Active. `core-api.openapi.yaml` is at `0.79.0`, `agent-api.openapi.yaml` at `0.14.0` and `matrix-session.openapi.yaml` at `1.0.0`.

- `core-api.openapi.yaml`: Kodera Control Plane & Workspace HTTP API.
- `agent-api.openapi.yaml`: Kodera Tenant Agent internal reconciliation contract.
- `matrix-session.openapi.yaml`: the Matrix session exchange native clients call on a tenant homeserver's client-API origin ([SRV-ADR-0027](../../apps/server/docs/adr/0027-matrix-session-exchange-for-native-clients.md)). It has one copy, `apps/server/contracts/`, and none under `apps/web/contracts/`: the console never calls it.

Licensed under `Apache-2.0`.

## Matrix session exchange 1.0.0

Status: Planned. The contract is written; the service is not built (B1 implementation plan, slice
K1). `matrix-session.openapi.yaml` is SRV-ADR-0027's fragment: `exchangeMatrixSession`
(`POST /_kodera/matrix/session`) and `signOutMatrixDevices` (`POST /_kodera/matrix/session/sign-out`)
on the server `https://{client_api_host}`, the origin Core will advertise in
`Tenant.matrix_session_exchange_url`. It adds the operation summaries and the licence the
contract lint requires. The `200` that carries the session requires `Cache-Control: no-store`.
Every `409`, `429` and `503` carries a required `Retry-After`. Its four
problem types, `account-not-ready`, `access-ended`, `exchange-unavailable` and `header-too-large`,
are registered in their own table of `apps/server/docs/api/CONVENTIONS.md` §14, not in §6. Neither
the Core nor the Agent API changes.

## Member blocks 0.79.0

Adds a member's private list of blocked members, additive for every existing client:
- `listWorkspaceUserBlocks` (`GET /organisations/{organisation_id}/workspace/blocks`) pages the caller's own blocks, newest first.
- `createWorkspaceUserBlock` (`POST` on the same path, with `Idempotency-Key`) answers `201` for a new block and `200` when the member was already blocked, `422` for oneself and `404` for anyone outside the workspace.
- `deleteWorkspaceUserBlock` (`DELETE /organisations/{organisation_id}/workspace/blocks/{membership_id}`) answers `204`, or `404` when the member is not blocked.

`WorkspaceUserBlock` is `id`, `membershipId`, `matrixUserId` and `createdAt`. `matrixUserId` is always present and is `null` when Core cannot name the Matrix account exactly. Clients do the hiding; Core changes nothing for the blocked member.

## Personal reminder notification kind 0.78.0

Adds `reminder` to the `Notification.kind` enum (`mention`, `invitation`, `moderation`, `document`, `reminder`), aligning the published Core API schema with the server `PersonalReminder` inbox notifications emitted by `reminder_dispatcher`. Because this expands a closed response enum (`contract:breaking`), strict pre-0.78 consumers that reject unknown kinds must adopt `0.78.0` (Web inbox decoding and rendering are updated in this release; iOS and Android client decoder updates follow in a dedicated mobile change).

## Sygnal-compatible Matrix Push Gateway & Native Push Subscriptions 0.77.0

Adds additive native push transport support to `PushSubscriptionRequest` (`PUT /push/subscriptions/{device_id}`) and declares `receiveMatrixPushNotify` (`POST /push/gateway/notify`, mounted at `/_matrix/push/v1/notify`):
- `PushSubscriptionRequest` gains optional `transport` (`webpush` default, `apns`, `fcm`, `unifiedpush`), `token`, `appId`, and `apnsEnvironment` (`production` default, `sandbox`) while preserving 100% compatibility with existing Web Push (`endpoint`, `p256dh`, `auth`) callers. Native tokens and UnifiedPush endpoints are sealed at rest under `KODERA_NOTIFICATION_SEAL_KEY` (v3 AAD binding) with a keyed HMAC-SHA256 `pushkey_digest` for O(1) gateway lookup.
- `receiveMatrixPushNotify` accepts bounded Sygnal-compatible Matrix Push Gateway v1 requests authenticated fail-closed in constant time against `KODERA_PUSH_GATEWAY_TOKEN`, strips all plaintext/sender/room-name fields (`DEC-3` zero-plaintext invariant), enforces live org/membership eligibility and foreground presence suppression, durably revokes permanently rejected tokens (`410`/`Unregistered`/`BadDeviceToken`), and returns `{"rejected": [...]}`.

## Per-channel `can_invite` and caller capabilities on `getWorkspace` 0.76.0

Adds additive caller capability booleans to `getWorkspace` (`GET /organisations/{organisation_id}/workspace`):
- `WorkspaceChannel.can_invite`: authoritative per-channel invite-link creation capability derived
  from the single backend helper shared with `createWorkspaceInviteLink`, accounting for org role,
  organisation state, workspace `invites_paused`, channel lifecycle (archived -> `false`), and
  channel visibility.
- `Workspace.can_invite`, `Workspace.can_create_channel`, `Workspace.can_manage_workspace`:
  workspace-level caller capabilities omitted while `state` is `not_initialised` and derived from
  the shared backend helpers backing `createWorkspaceInviteLink`, `createChannel`, and workspace
  administration. Every capability fails closed (`false`) when restricted, inactive, or ineligible
  for the caller's lane/realm; `invites_paused` disables `can_invite` (workspace and per-channel)
  only, while `can_create_channel` and `can_manage_workspace` remain governed by role, active
  organisation state, and direct tenant access.

## Verified Matrix sender resolution for abuse reports 0.75.0

Adds `resolveAbuseReportSenders` (`POST /organisations/{organisation_id}/workspace/reports/resolve-senders`,
scope `workspace_report:create`), a current-authority read that maps up to 50 Matrix user IDs in a
visible channel to canonical Core membership UUIDs. Uses `POST` with a strict JSON body so Matrix
user IDs never appear in URL query strings or access logs, takes no `Idempotency-Key`, and stores
no replay record. Every candidate sender is verified strictly against the organisation tenant's
authoritative Matrix homeserver domains, active organisation membership, usable realm subject, and
current channel visibility (`may_view`); unmatched, malformed, foreign-domain, inactive, or
non-visible senders are silently omitted from `members`, and no private member facts are disclosed.

## Native Matrix session discovery 0.74.0

`Tenant` gains two read-only fields on `getTenant` and `listTenants`.
`matrix_session_exchange` is the stored desired state, immediately true when enabled so Fleet
can deliver the service before an agent reports. Clients use only `matrix_session_exchange_url`:
it is null until the tenant is eligible for dedicated-realm exchange, its organisation has a
recorded member set, a validated client-API host is recorded, and the latest agent report says
the socket is serving within the last 300 seconds. Then its exact value is
`https://{matrix_client_api_host}/_kodera/matrix/session`; append `/sign-out` for sign-out.
The default example remains disabled (`false`, `null`). Core continues to refuse ID tokens.

## Confidential relay operation outcomes 0.73.0

`readConfidentialOperation` answers Core's outcome of a device's own epoch Commit or KeyPackage
claim: the device posts the exact signed request it sent under that operation's UUID
`Idempotency-Key`, and Core checks its device proof as for the relay POST. The answer is
`accepted` (with the epoch and the commit sequence and SHA-256, or the claimed KeyPackage), read
from the signed commit envelope or the KeyPackage claim record under any key; `refused` with a
recorded refusal (for a commit, of those signed bytes under any key; for a claim, of that key);
`superseded` when the room has passed the request's epoch without accepting it; or `unknown`.
`commitConfidentialEpoch` and `claimConfidentialKeyPackage` take a canonical UUID key
(`ConfidentialOperationKey`, 400 otherwise, before any effect), record a refusal at admission
or from the effect while the room has not passed the request's epoch, refuse another request
under a key Core has decided with 422 without effect, and answer an accepted request again under
current admission (403 for a caller no longer allowed, nothing recorded). An accepted commit is
answered with `commitSha256` and the roster Core recorded for it; without that evidence (a Megolm
room, or an MLS epoch carried over from before Core recorded rosters) the answer names no roster,
so `ConfidentialEpochCommitted.deviceIds` is optional. An accepted claim whose package bytes are
gone is answered with 410 `package-unavailable` (a problem type the registry gains), never a
refusal, and a final 404 once its target device is no longer active. The read takes no lock.
Compared with `0.72.0` this narrows the commit and claim key to a UUID and makes the commit
answer's `deviceIds` optional. This version follows `0.72.0` of the verification-bundle change.

## Next verification revision on a stale bundle 0.72.0

A stale `revision` on `publishDeviceVerificationBundle` gets a 409 that carries
`X-Kodera-Next-Verification-Revision`, so a client without local metadata can re-sign once at the
revision Core expects. Core's CORS edge exposes the header to the Console origin.

## Channel deletion and category role overrides 0.71.0

Core exposes permanent admin channel deletion plus category role override reads, atomic replacement
and child-channel synchronization. Inheriting channels combine category defaults with channel-specific
precedence; synchronization filters capabilities by channel kind and preserves delegated policy limits.

## Google Drive and Microsoft Teams connectors 0.70.0

Status: Implemented in source. `WorkspaceImportSource` adds `google_drive` and `microsoft_teams`;
`CoexistenceBridgeSource` adds `microsoft_teams` alongside canonical Graph `19:...@thread.*`
channel identifiers.

## Controlled external Matrix coexistence 0.69.0

Status: Implemented in source. `CoexistenceBridgeSource` adds `matrix`; workspace and
channel identifiers admit external Matrix server names and canonical room IDs (`!room:server`), bounded
at 128 characters. Matrix room server suffixes must match the configured external server;
local homeservers, IP literals and bridge echo markers are refused by the service.
Slack and Discord identifier constraints are unchanged.

This expands a closed enum and requires `contract:breaking`. Server/web copies, pins,
generated clients and developer documentation are refreshed together.

## Vertical workspace templates 0.67.0

Status: Implemented in source. `WorkspaceTemplateId` adds `hackathon`, `higher-education`,
and `nonprofit-foundation`. Each vertical has text and audio channels, collaborative
starter Pages, and a typed collection with table and board views. All three use the
existing v2 customization, warm-pool claim and resumable application pipeline, with
`dark` as their default theme. The onboarding selector includes French and English copy.

This expands a closed enum and requires `contract:breaking`. Generated clients and
contract pins must be refreshed together with the byte-identical server and web copies.

## Agent increment 0.14.0

A tenant-bound bearer credential can post socket state, sweep failure and the last sweep
time to `/agent/v1/exchange-status`. Core uses its receipt time for freshness and for the
first uninterrupted stop after disablement (SRV-ADR-0027).

## Agent increment 0.13.0

Status: Implemented. Shared workspace channel commands carry organisation scope even
when the workspace uses its own credential. Optional `matrix_room_id` is Core's exact
durable binding for ownership-verified legacy policy repair. Unknown bindings remain
blank; aliases and agent-local caches cannot establish that ownership.

Room bindings and `guest_grants[].room_id` accept both Matrix v12 domainless IDs
and legacy server-qualified IDs, bounded to 255 characters. Dedicated agents report
up to 50 ownership-verified `deleted_channel_rooms` and/or
`checked_deleted_channel_ids` whose aliases are absent. Core validates and persists
both under the workspace lock; absent-alias checkpoints advance later recovery
batches without failing live-channel convergence. These fields are optional and
are discarded for stale acknowledgements. Command result bodies alone allow 2 MiB
through the deployment WSGI guard; other routes retain their 1 MiB limit.

## Workspace increment 0.43.0

Status: Implemented. `apps/server` routes every operation of this increment — moderation,
invite links, attachments, URL previews, the notification inbox, empty-body push wakeups,
workspace documents and collaboration tickets are the Wave 2B and Wave 3 boundaries
recorded in [`docs/specs/collaboration-status.md`](../../docs/specs/collaboration-status.md).

The additive Core contract declares moderation and reports, reusable invite links,
checksum-bound attachments, public-target URL previews, a private notification inbox,
empty-body push wakeups, workspace documents and short-lived collaboration tickets.
OpenAPI declarations and routed handlers are not evidence of a live deployment; server
and client implementation lanes supply their own runtime proofs.
There is no chat-to-document promotion operation.

Acceptance requires byte-identical server/web copies, the explicit cursor inventory,
valid response examples, and generated web types pinned to the exact contract Git blob SHA in
[`apps/web/contracts/contract.lock.json`](../../apps/web/contracts/contract.lock.json) (supporting
both merge and squash integration; see [`apps/web/contracts/README.md`](../../apps/web/contracts/README.md)).

Moderation is a workspace grant on a current organisation membership; it does not add
an organisation billing role. Moderators cannot target owners or administrators.
The agent 0.6.0 projection adds optional bans and expiring mutes to the existing
channel-members reconciliation command, preserving older producers.

URL previews reuse the established RFC 9457 `forbidden` type with the closed
`blocked-target` / `private-target` reason vocabulary. The resolver must validate all
answers and pin the connection separately for every redirect. Push subscriptions
must apply that outbound transport policy too. Push wakeups carry an empty body.

A collaboration ticket is valid for at most five minutes, one organisation and one
document. Viewers can receive sync and awareness but cannot submit state updates;
refusal is audited. Templates are `spec`, `adr`, `meeting_notes` and `runbook`.

## Collections, quotas, billing artifacts and privacy increment 0.44.0

Status: Implemented in source (`apps/server` routes the collection
([`apps/server/apps/docs/api/urls.py`](../../apps/server/apps/docs/api/urls.py)), quota,
credit-note, and GDPR/privacy export and deletion HTTP endpoints in
[`apps/server/apps/orgs/api/privacy.py`](../../apps/server/apps/orgs/api/privacy.py));
statutory retention worker execution and archive storage activation remain operator-gated per
[`PRIVATE_EXPORT_RUNTIME.md`](../../apps/server/apps/orgs/PRIVATE_EXPORT_RUNTIME.md) and
[`docs/specs/collaboration-status.md`](../../docs/specs/collaboration-status.md).

The additive contract defines typed collection properties and values, saved table,
board and list views, bounded server-validated queries and document-backed rows.
Every collection and row follows current workspace visibility and document editor
permissions. The query body carries filters and sorts; its shared `cursor` and
`limit` query parameters retain the existing signed cursor envelope. A row removal
removes collection membership, while document deletion remains a separate operation.

Workspace quota usage and limits describe seats, reserved and committed media bytes,
and pages. A null configured limit explicitly means unlimited. Writes reserve usage
server-side in the same transaction as their mutation. Capacity refusals distinguish
seat/page subscription exhaustion (402), media bytes (413) and request rate (429).

Invoice downloads preserve their PDF default and accept an optional `format=xml`.
Credit notes gain the same download surface. Artifacts bind immutable Core snapshots:
PDF/A-3 with embedded Factur-X EN 16931 XML, invoice code 380 and credit-note code 381.
Core remains the gap-free numbering and legal invoicing authority; a payment collector
never becomes a second invoice authority. Persisted VIES evidence distinguishes
valid, invalid, unchecked and unavailable outcomes without changing issued snapshots.

Account export/deletion binds the current person; workspace export/deletion requires
its current owner. Distinct lifecycle schemas prevent exporting a workspace through
an account request or reporting an export-ready deletion. Resumable signed export
archives carry checksums and expiry. Deletion revokes active access and retains only
lawfully required accounting snapshots under the ten-year retention clock; legal
holds and pending retention remain explicit states. A last owner transfers ownership
before deleting their account.

OpenAPI declarations and routed handlers are not evidence of a live deployment,
certified billing documents, a reachable VIES service or completed data deletion. Server
and client implementation lanes supply their own runtime proofs.

Offline acceptance uses `apps/server/contracts/check_wave_surfaces.py --selftest`,
which also runs the 0.44.0 checks and named refusal mutations. Acceptance additionally
requires contract byte parity, the authorization matrix and cursor inventories,
OpenAPI lint and compatibility classification, regenerated web consumers and the
current contract Git blob pin in [`apps/web/contracts/contract.lock.json`](../../apps/web/contracts/contract.lock.json) (supporting merge or squash integration).

## Collaboration, Sovereignty, Extensions & Self-Serve increments 0.45.0–0.64.0

Status: Implemented in `apps/server` and `apps/web` (`core-api.openapi.yaml` `0.65.1`); operator feature flags (`KODERA_E2EE_RELAY_ENABLED`, `KODERA_AI_GATEWAY_ENABLED`, `KODERA_CHANNEL_GOVERNANCE_ENABLED`, `KODERA_BILLING_ENABLED`) gate optional subsystems at runtime.

- **`0.45.0–0.51.0` (Waves 6–9):** Outbound extension runtime v2, `Slack`/`Discord`/`Notion` workspace importers, `.well-known` discovery, `Kodera Passport` PKCE cross-workspace magic-link sessions, voluntary `#proximity` epoch-lease check-ins, and `/organisations/{organisation_id}/confidential/*` HPKE KeyPackage & opaque envelope relays.
- **`0.52.0–0.58.0` (Wave 10 & Governance / Sovereignty):** Bilateral `PartnerChannelAgreement` bridges and `single_channel_guest` grants, operator-gated confidential room/session directory, consecutive MLS epoch provisioning and proof-bound cross-signing bundles, workspace identity/mode administration, sovereign `ai_gateway` (written translation and multi-party consent-gated live call captions), Community boosts, VIP passes and DAC7 reporting, CalDAV calendar sync and zero-PII `.ics` booking, and the `0–100` cybersecurity posture advisor.
- **`0.58.1–0.60.0` (Extensions, Experience & Key Backup):** Declarative `kodera.widget.v1` action relay and web extension marketplace, sanitized RIFF/WebP custom emojis, scheduled messages, personal reminders and per-member *Kodera Labs* preferences, and operator-gated server opaque `KVKB1` key-backup publication (`GET`/`PUT`/`DELETE /organisations/{organisation_id}/confidential/key-backup`).
- **`0.61.0` (Self-Serve Onboarding):** Cardless shared-realm SMB workspace creation (`POST /api/v1/workspaces/self-serve`, `Idempotency-Key` required, `<= 5` seats, `< 5 s`) and `shared_realm` / `plan_tier` metadata on `MeMembership` (`GET /api/v1/me`).
- **`0.62.0` (Document Subteam Grants):** Editor-managed conditional `@subteam` document grants, shared Core and live collaboration authority, and confidential channel membership fences.
- **`0.63.0` (Stripe 2025-02-24.acacia & Project Isolation):** `receiveStripeWebhook` `api_version` allowlist gains `2025-02-24.acacia` and documents `samourai_project` foreign-event filtering.
- **`0.64.0` (Workspace destinations):** Optional shared/dedicated hosting metadata and canonical web destinations on Passport, Me memberships and Tenant responses; existing request and discovery surfaces are unchanged.

## Workspace invite privacy binding 0.65.0

Status: Implemented. Invite previews include an optional `organisationId` response field, emitted by Core and retained in replay responses so workspace erasure can resolve their ownership without retaining invite codes.

## Generic Markdown import source 0.66.0

Status: Implemented. `WorkspaceImportSource` gains `markdown`, a bounded Markdown ZIP archive that previews and imports as native documents. Only `.md` files become pages (no Notion CSV collections and no 32-hex title stripping); every other admitted entry is counted as an omitted asset, and the same archive, active-content, and path-traversal bounds as the other sources apply. The channel-mapping Matrix replay path remains restricted to `slack` and `discord`.
