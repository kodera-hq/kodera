# Extensions, native workspace imports and optional digests

Status: Implemented in source; live external provider credentials remain operator-provisioned.

Issue #85 covers the dispatcher/importers. This package also routes the customer extension
marketplace, workspace installation, checkout, and declarative `kodera.widget.v1` action relay
endpoints, plus opt-in metadata digests and additive SDK rotation helpers. It introduces no
infrastructure credential, default app-secret provider, SMTP transport or live provider operation.

## Dispatcher and authority

Installation, rotation, queue, reconciliation and inspection services require current workspace
owner/admin authority. Organisation, workspace and current actor locks serialize revocation;
dispatch checks the creator's current owner/admin membership and identity again. A revoked or
cut-off workspace cannot start another installation or send a queued delivery. The customer API
router mounts the workspace migrator dry-run/execution, bounded coexistence bridge, extension
marketplace listing/checkout/installation, and `kodera.widget.v1` action relay HTTP endpoints;
background operator dispatch, mail digest, retention sweep and CLI commands run out-of-band.

`manage_extension` supports install/rotate/revoke/inspect/enqueue/reconcile. The organisation
and installation are explicit; an authenticated customer access token arrives on stdin, never
argv, logs or persistence. Admission uses Core's existing pinned trust and customer-lane guard.
`dispatch_extensions --once --max-jobs N` loads the explicitly configured
`KODERA_EXTENSION_SECRET_PROVIDER_FACTORY` afresh per claimed job. No provider is inferred;
without one, dispatch refuses before claiming. Signing keys never enter database rows or the
process environment. The factory must implement the approved deployment's application-secret
lookup and generation provisioning before production cutover.

Each delivery has a stable id, immutable scoped event bytes/digest, hashed idempotency key,
lease fence, bounded attempts and inspectable outcome. The primary signature stays exactly
`v1=HMAC-SHA256(timestamp + '.' + rawBody)`. The signed v2 body additionally binds organisation,
installation, delivery id, event type and key generation. During at most 24 hours of absolute
grace, a separate `X-Kodera-Previous-Signature-256` header carries the old-key signature over the
same bytes. Reused key material refuses. Existing v1 SDK functions are unchanged; the additive
SDK helper validates trusted generation/scope/grace, rejects in-process replay and refuses a
verified receiver clock rollback before cache pruning, including after refused replay/capacity
attempts. Unauthenticated input never advances that clock. Receivers
must persist delivery ids with their effects for durable idempotency. New key distribution and
receiver adoption remain an explicit cutover; legacy receivers need the current key.

Every attempt uses `apps.media.outbound.request`, with one complete public DNS resolution,
pinned TCP address, TLS hostname validation, a five-second absolute deadline, no redirects and
a 32-KiB response bound. Known retry responses use bounded exponential backoff, at most eight
attempts. Lost responses, unexpected transport errors and expired in-flight leases enter
`needs_reconciliation`; they are never blindly retried or called successful. Current owner/admin
observation plus `urn:kodera:evidence:UUID` explicitly releases, confirms or abandons an ambiguous
attempt. That attestation is labelled as such and is retained immutably with its attempt binding.

## Offline native imports

`import_workspace --organisation UUID --source slack|discord|notion|markdown --archive PATH` takes its
customer token on stdin and processes at most 25 new/refused objects per invocation. Repeated
invocations resume using durable workspace/source/object digest mappings. Exact reruns reuse
native ids and preserve local edits; changed source objects conflict. Current access is checked
on every item and replay. Quota or permission refusals never leave a partially written page/row.

Supported inputs are Slack channel exports with users/channel manifests and dated JSON files;
a Discord channel JSON export; Notion Markdown/CSV ZIP trees; and generic Markdown ZIP archives
(`source=markdown`, where `.md` entries become native page hierarchies without Notion 32-hex title
stripping or CSV collection inference, and admitted non-Markdown entries report as omitted assets). Native pages retain source
author names/ids and timestamps as explicit imported attribution; the actual Core creator stays
the authenticated member. Folder/channel hierarchy becomes native parent links. CSV columns
infer bounded text/number/checkbox/date properties and create real table Collections with native
row pages. A resumed row retains its frozen CSV property ids/types; removed or retyped current
properties produce a per-item `import_collection_schema_changed`/409 refusal before native page
work. Property display edits and prior imported pages are preserved; restoring compatible types
permits an explicit later resume. The existing document create/patch and Collection services enforce Yjs, permissions,
tree rules, database quotas and conditional row writes.

ZIP input is capped at 20 MiB, 40 MiB expanded, 2 MiB per entry, 1000 entries and 100:1 compression,
enforced via streaming 64 KiB chunk decompression before materializing entry bytes so forged
central-directory `file_size` headers cannot bypass limits; only Stored and Deflate codecs are
admitted before any member opens. Discord exports accept both raw `.json` channel files and `.zip`
archives. Binary media assets (`.pdf`, `.png`, `.jpg`, `.jpeg`, `.gif`, `.webp`, `.ogg`, `.oga`,
`.webm`) are verified against magic-byte MIME headers and rejected if disguised markup/script
markers are present. Zero-mutation dry-run (`imports.preview` / `dry_run=True`) runs under
`SET LOCAL transaction_read_only = on`, matches non-bot emails read-only against active
organisation memberships without granting local privileges or creating accounts, and reports
pre-flight warnings. Idempotent Matrix room/thread history replay uses deterministic `kodera-imp-...`
transaction IDs with `m.thread` relations, strictly refuses confidential channels (`403`) on both
HTTP queueing and worker replay, queues `queued_matrix` records when `matrix_transport` is absent,
and drains via `dispatch_extension_coexistence --once`. Bounded live coexistence bridges
(`CoexistenceBridge` and 7-day `CoexistenceReplayGuard`, included in erasure receiver inventory as
`urn:kodera:coexistence-bridge:UUID:endpoint-sha256:HASH`) seal signing secrets with AAD
`kodera-coexistence-v1:` + `org_id` + `bridge_id`, verify 300-second HMAC freshness in constant
time before acquiring row locks, queue verified HTTP events (`202`), enforce anti-echo loop guards,
re-verify owner/admin authority and non-confidential channel state around every delivery (with
compensating Matrix redaction on concurrent revocation and retryable network failures), and route
egress through `apps.media.outbound.request(..., pool="webhook")`.

## Opt-in digest and existing outbox

Digests default off. `set_digest_consent` changes only the authenticated member's consent and
version. `schedule_digest` queues one bounded period through the existing sealed outbox. Its
content contains only current-visible changed-page/Collection counts and period metadata;
no document title, message text or attachment is copied into mail. Resource-id bindings and
consent version are checked again at the actual sender boundary. The narrow sender hook holds
organisation/workspace/member/identity/consent fences through the existing bounded SMTP attempt;
a committed revocation wins before sending. Lost SMTP outcomes retain the existing sender's
reconciliation semantics. Other mail templates keep their original path.

The new `workspace_digest` catalogue entry is explicitly draft and `approved = false`. Remote
transport holds it until human copy approval. No transport is configured here; only an owned
local SMTP capture was used to qualify the mechanism. Customer preference/console routes and
UI integration remain a release gate; the commands and backend are usable by an authenticated
operator without inventing a public HTTP contract.

## Nonstatutory expiry and erasure hooks

Delivery event bodies expire after at most seven days. Claims, dispatch and reconciliation
refuse expired/purged work. `purge_extension_payloads --limit N` clears expired bodies under row
locks, preserving only hashed idempotency/event digests and minimal outcome evidence. Expiry
cannot be extended; a purged body cannot be restored. These are not accounting records and no
ten-year statutory rule is applied to them.

`extension_erasure_step(erasure_id, organisation_id, cutoff_at, inventory_sha256, limit)` is
one bounded `SECURITY DEFINER` operation for the separate restricted retention processing role.
`retention.worker_step` calls that exact SQL boundary. The function fixes its search path, revokes
PUBLIC execution, caps the shared payload/metadata row budget at 1,000 and sets local lock and
statement bounds. It grants no raw extension reads or writes and cannot admit a new Core request.
Missing Core journals, private inventory-digest helper or approved intent refuse before mutation.

Every call verifies the immutable Core request, recomputes its inventory digest, and binds the
organisation, exact cutoff and required provider domains. The first call captures an immutable
local admission only when every receiver matches the authoritative inventory. Later progress may
remove a subset of those receivers; a bare local cutoff marker cannot manufacture admission.
It immediately fences installations and digest consent, but respects `purge_not_before` before
erasure-driven payload or metadata deletion. Existing earlier ordinary TTLs are never extended.
Metadata disposal requires local payload absence and all cutoff-bound verified provider receipts,
including `external_extension_receivers`. A single missing receipt holds every metadata row.

The scoped teardown removes decisions/attempts/deliveries, import mappings/reports, digest
linkage and installation endpoints before Core document purge. Immutable admission and cutoff
markers remain to prevent replay drift and resurrection. Ordinary evidence edits/deletes remain
refused. The obsolete owner-ORM cutoff and metadata-purge helpers are removed; all erasure-driven
disposal uses the approved request-bound boundary. The ordinary seven-day expiry command remains
limited to already-expired event bodies. `native_documents_released` reports actual import-mapping
FK absence independently of remote receipts, allowing Core native purge when no local blockers
remain while full completion stays held on provider proof.

Before deleting metadata, capture `receiver_inventory(organisation_id=...)`: each exact receiver
is `urn:kodera:extension-installation:UUID:endpoint-sha256:HASH`. All installations, including
revoked ones, are included conservatively. `external_extension_receivers` is a separate required
proof domain. A cleared local payload or deleted metadata never proves receiver erasure. Native
imported documents use the Docs purge graph. Account-only erasure and complete private exports
also need explicit extension coverage before their lifecycle gates can close. Disposal migrations
are intentionally irreversible because erased payloads cannot be restored.

## Qualification and limits

Focused tests exercise actual pinned PostgreSQL16, native Yjs transforms and local SMTP capture,
plus real shared-egress synthetic DNS/socket/TLS vectors and Python-produced SDK signatures.
See the PR evidence for exact executed counts, refused mutations and remaining integrations.
No external server, cloud credential, customer archive, real mailbox or app secret was contacted.

Production remains held on central audit registry/contract cutover, app-secret provisioning/receiver rollout, public installation and
console/dead-letter contracts, digest preference UI and human copy approval, approved mail
transport, complete external export/erasure providers and operational scheduling. The local
backend and commands do not imply those integrations are deployed or certified.

## Controlled external Matrix coexistence

Matrix bridges bind one non-confidential text channel to an external server and a canonical
`!room:server` room ID on that server. Mutable room aliases are refused. Server names are canonical lowercase DNS names, optionally with a
port; IP literals, localhost and the local `KODERA_SYNAPSE_SERVER_NAME` host are refused.
An unset local server name refuses Matrix bridge creation.
Slack and Discord identifiers keep their existing bounded alphanumeric punctuation rules.

Inbound Matrix events use the existing timestamped HMAC webhook envelope. Adapters may send
`origin`, `room_id`, `$`-prefixed `event_id`, `sender`, `sender_display_name` and
`content: {"msgtype": "m.text", "body": "..."}`. Full event and sender IDs are hashed into
bounded, collision-resistant replay and attribution identifiers. Notice/non-text events,
bridge content/unsigned markers and reserved bridge senders are rejected before delivery.
Relayed messages carry an explicit bridge marker and an empty `m.mentions` object, with
room-wide mentions neutralized. Inbound Matrix event IDs cannot be queued outbound, even
without sender metadata. HMAC authentication precedes lifecycle checks; unverifiable secrets
return 401, and the legacy `v0` scheme is restricted to Slack.
The origin header and 60-second content echo fence remain active. This controlled relay does
not enable unrestricted homeserver federation or import external roles.

Migration 0017 admits Matrix identifiers. Downgrade first deletes Matrix replay guards and
bridges, then restores the Slack/Discord-only constraints, with bounded database lock and
statement timeouts in both directions. User triggers are disabled only for the transactional
Matrix bridge/replay deletion and re-enabled before restoring constraints. Downgrade permanently removes Matrix bridge state.

## Scoped principals and community automation

Status: Implemented

Agent principals have a mandatory human owner/admin sponsor, explicit non-confidential channel
allowlists and a closed scope vocabulary. Creation and rotation return a one-time `kda_` token;
only its SHA-256 digest and display prefix are stored. These responses bypass persisted
idempotency replay storage. Dispatch serializes rate counters, rechecks sponsor authority and
channel confidentiality, neutralizes collective mentions and writes sponsor-attributed audit
evidence. The returned receipt describes local acceptance; it does not assert remote delivery.

Community rules use closed configuration schemas capped at 8192 canonical UTF-8 bytes and 25
active rules per workspace. Hosted workspaces include three starter rules; Community mode opens
all 25. Evaluation is a deterministic dry run with bounded literal scans and no mutations.
Digest scheduling, message delivery and automatic role assignment are separate execution work.
Both resources participate in cutoff revocation, guarded retention and approved erasure.
