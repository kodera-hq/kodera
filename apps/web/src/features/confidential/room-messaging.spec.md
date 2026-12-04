# Confidential room messaging boundary

Status: Partial implementation — plaintext refusal, the unavailable/unverified/verified labels and an MLS vertical slice for confidential channels (text over the Core relay, through the device worker, with encrypted local history) are implemented; sealed files in the panel, catch-up across several membership changes, Megolm, release qualification and Core/Synapse interoperability are deferred.

## Contract and product behavior

A room's immutable `m.room.create` content carries `io.kodera.room.confidential`
with `io.kodera.mls.v1` or `m.megolm.v1.aes-sha2`. Its creator and matching
`m.room.encryption` author must be the local `@kodera-agent` account. This is the
existing server policy marker, not a new client flag. It describes policy; it
cannot attest ciphertext, device admission, room membership, key possession or
successful authentication. No user-facing confidential-room creation control is
introduced. [SRV-ADR-0026](../../../../server/docs/adr/0026-immutable-confidential-room-boundaries.md)
remains proposed and its release boundary remains in force.

The production Espace store defaults every unknown or marked room to refusal.
It admits ordinary plaintext messaging only after creation state is available
and contains neither a confidential marker nor an encryption event. After this
session observes either protection indicator, removing it cannot enable a
plaintext fallback. Unsupported markers, mismatched algorithms, additional
encryption fields and foreign state authors quarantine the room.

Matrix rooms carrying the marker still show keys unavailable: no Matrix room
actor exists. Headers distinguish ordinary workspace messaging, public
Community rooms and confidential protection. A public Community label requires
the canonical `community.` homeserver and a public join rule; transport
openness alone is never labelled confidentiality. A confidential channel's
messages use the MLS relay described below, never the Matrix timeline. Its
header says `confidential-verified` only when `classifyConfidentialSession`
finds a ready session, this device in the roster with the signing key its
worker holds, and for every other roster device a locally verified
cross-signing bundle for exactly its roster signing key whose master key a
person pinned on this browser after comparing the security code over a trusted
channel. A valid bundle alone proves key possession, not identity, so it is
never enough. Anything weaker is `confidential-unverified`, and no session is
`confidential-unavailable`. None of the three permits plaintext.

Message bodies, edits, thread replies, attachment references, reactions, failed
message resends, pin updates, read markers, older-history pagination and typing
submissions refuse or fail closed before SDK transport in a protected or unknown
room. The Matrix transport rechecks policy after SDK encryption/scheduler awaits
and before each actual fetch, including credential refresh retries.
Unauthenticated incoming plaintext and encrypted envelopes render no messages,
threads, pins or recent-writer ordering. Protected room views are never saved
to the plaintext timeline cache. Cached plaintext is withheld before fresh
creation-state classification; ordinary rooms resume their existing live-cache
writes after sync. Logout still wipes the cache.

Uploads require a live room authorization callback before file preflight and
again after asynchronous preparation. The upload path rechecks it before each
Core mutation invocation and immediately before dispatching storage bytes. Both
Core mutations also enforce a synchronous pre-check and a final request-guard
middleware inside `src/api/client.ts` after asynchronous API middleware and
across credential-refresh retries, keeping `src/api/client.ts` as the sole Core
API native `fetch` module.
An upload begun in an unavailable protected room emits
neither ticket metadata nor plaintext bytes. Both the composer and workspace Files panel bind
the callback to their actual Espace store. An upload already dispatched for an
ordinary room cannot retract bytes; the server's immutable creation boundary
prevents converting an ordinary room into a confidential one. Confidential
upload wiring still requires ciphertext bytes and opaque metadata; dispatch
guards alone do not encrypt an ordinary attachment.

`attachment-crypto.worker.ts` implements attachment AEAD. Its ciphertext
digest describes ciphertext bytes. In a confidential channel the device worker
seals each file with it, keeps the secret descriptor, and carries it only
inside the MLS application payload; the page uploads opaque ciphertext under a
random `.bin` name as `application/octet-stream`. The public upload transport
still never sees a key, file name or type.

## Confidential channel MLS slice

`ConfidentialChannelPanel.tsx` (a lazy chunk) replaces the Matrix timeline and
composer for a channel flagged confidential. `ConfidentialRoomController`
orchestrates the Core relay (`confidential-room-http.ts`) on the page and sends
every cryptographic step as a `room` command to the device worker, where
`ConfidentialRoomEngine` (`confidential-room.worker-core.ts`) hosts the 9A
`BrowserConfidentialRoom`. Room checkpoints and the single pending send live in
the worker's `ConfidentialStateStore`; the page never receives key material.
The engine honours the 9A host contracts: the ordered feed is drained before an
epoch change, a stored change is republished only from `pendingCommit()` after
`restoreRoom`, a withheld or refused change is aborted by its outbox ID, reads
refused with `Conflict` retry after confirm or abort, and deliveries are
acknowledged only after the worker wrote the message to the room's encrypted
history. Because the frozen 9A ABI releases a stored change without checking
its recipients, the engine checks that every device the stored commit names is
in the fresh relay roster; otherwise it aborts the change by outbox ID (Core
never accepted it). Creating or joining a room rebinds the device's KDH1
record atomically with the first room write, and refuses while a device HTTP
operation is pending.

The relay room is never typed, pasted or cached. Core's discovery resolves it
from the channel UUID for a participating device; a device that is not yet a
member sees its own device ID to share with an owner or admin, and the panel
looks again until the add lands. The controller reads, opens or shows nothing
from the relay before discovery names this channel and room; a relay bound to
another channel or room is refused for the rest of the session. Room creation
keeps one operation key until Core answers, so a lost response replays; when
Core already holds a relay created for this device alone at epoch 0 and the
local group is missing, the controller creates it. KeyPackage claims keep one
operation key per room, target and epoch until the claim is used or refused.

The read cursor advances only past an envelope that was fully handled, and an
add is staged only after the drain reached the relay's head. Any failure
closes the local handle, so Retry restores from IndexedDB and publishes or
aborts a staged change first. After an add Core confirmed, the snapshot lists
the new device and drops the earlier verification before the next read.

Core serves only the current roster, while native join and apply check the
members at the envelope's own epoch. A Welcome or commit older than the head
that native refuses therefore stops the room with `catch-up-required`
instead of guessing; an owner rotates the room or adds the device again.

Each device keeps the last 200 delivered or sent messages (at most 1 MiB) in
an AES-GCM record under a non-extractable key derived in the worker from the
device vault seed, bound to the owner, workspace, member, device and room. A
device added to a room receives no history from before its Welcome.

Sealed files are off in the panel: the worker engine still seals and opens
them (tested), but the device worker injects no attachment primitive until it
reads `File` bytes itself and applies the active-file preflight. Received file
names are listed, never opened or downloaded. In the worker the first
descriptor for an attachment ID wins: a later message reusing a known ID is
consumed, acknowledged and not shown.

A narrow successful native channel join emits `channel_joined` with only
`kind: chat|voice`, using the existing event dispatcher. It carries no room,
member, workspace or content identifiers, and does not fire on room navigation.

## Concrete missing lifecycle

The checked-in generated module exposes `BrowserMlsDevice` and
`BrowserMlsHttpDevice` for persisted signer creation/restoration, device
registration and KeyPackage publication only. `browser_bindings.rs` explicitly
excludes room operations. The existing Rust MLS engine supplies authenticated
room operations and durable checkpoint primitives, but the browser binding does
not export the room actor or the atomic room-store CAS boundary. Matrix SDK
crypto is not initialized by Espace. Neither a state marker nor a successful
device-publication status supplies a room session.

The remaining integration must expose native create/join/open/seal/open-envelope
operations through the existing dedicated device worker, bind trusted current
rosters and authoritative Core room IDs to immutable Matrix rooms, validate
welcome/commit relay ordering and receipts, and atomically persist ratchet,
epoch and replay state before acknowledging or publishing output. It must
handle removal/rekey, conflicting writers, failed acknowledgements, restart,
auth retirement and replay without recreating keys or retry budgets. Attachment
secret descriptors must stay inside that worker and enter only an authenticated
room payload. Download authentication must precede Blob URLs and previews.
The current implementation intentionally has no test-key, shared-key or
main-thread native-import escape hatch.

## Acceptance evidence

`room-boundary.test.ts` exercises both algorithms, malformed markers, foreign
state authors, mismatched encryption, marker/encryption removal, unknown state
and independent room classification. The real Matrix SDK controlled-HTTP store
tests verify no message/thread rendering or message/edit/thread/reaction/resend
transport for protected rooms, unknown-room refusal, state-only quarantine
updates and a real SDK send held across a protection-state change. The final
Matrix fetch fence runs inside access-token refresh retries and after SDK
encryption/scheduler awaits. A refresh-retry adversarial test changes protection
while credential renewal is pending and checks that no second request leaves.
Protected audio is refused before the call controller can request a token or
start capture. Ordinary teardown grants one finite dispatch capability for an
already active typing notice: an exact PUT to the current member’s typing
endpoint with the body `{"typing":false}`. The final fence consumes it once,
requires an ordinary or Community boundary at dispatch, and refuses unknown,
protected, foreign-member, opaque-body and content-bearing requests. Sign-out
grants no cleanup capability and revokes any pending one. Other retired work
remains refused; protected notices expire at their existing server timeout. Queue and upload tests verify authorization changes across asynchronous
preflight and ticket issuance cannot dispatch plaintext storage uploads. Cache
tests verify no pre-classification plaintext restore and ordinary post-sync
writes. Attachment primitive tests cover AEAD tamper, wrong scope/epoch,
ciphertext digest and descriptor tamper separately.

`confidential-room.worker-core.test.ts` runs the engine and controller over the
compiled WASM, a real IndexedDB-backed store and an in-memory relay: create,
add, Welcome join, text and sealed attachments both ways, restart restoring the
encrypted history without re-delivery, a stored change Core never accepted
aborted on Retry, one whose response was lost republished and confirmed, abort
on a relay conflict, a refused envelope read again, the page budget refusing an
add, the post-add badge reset, `catch-up-required` after two adds, binding
before any read, an interrupted creation finished, files refused while off,
attachment descriptor and size forgery refusal, and refusal while a device HTTP
operation is pending. `ConfidentialChannelPanel.test.tsx` covers the locked,
resolving, not-a-member, create-retry, existing-room, awaiting-Welcome, pinned
and unpinned, unverified, rekey and wrong-channel states, with a facade that
turns `busy` during every request.

Status: Deferred — sealed files in the panel (worker-side `File` reads and the
active-file preflight), per-commit rosters from Core so members catch up across
several membership changes, Megolm and rooms above the MLS member bound,
outgoing-send recovery across reloads, device removal and rotation UI, the
Matrix room actor, real Core/Synapse interoperability and release
qualification.
