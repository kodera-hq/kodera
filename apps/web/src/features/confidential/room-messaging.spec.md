# Confidential room messaging boundary

Status: Partial implementation — plaintext refusal, the unavailable/unverified/verified labels and an MLS vertical slice for confidential channels (text over the Core relay, through the device worker, with encrypted local history) are implemented; sealed files in the panel, Megolm, release qualification and Core/Synapse interoperability are deferred.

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
`restoreRoom`, a refused change is aborted by its ID (only on positive evidence
that Core did not accept it), reads
refused with `Conflict` retry after confirm or abort (the shipped wasm ingests a
peer message at a staged change's epoch without `Conflict`; the branch stays for
a native refusal and is tested through the port: the staged change is published
and confirmed, the room reopens over a fresh page and reads the message, and
with no staged change the ingest is tried once more), and deliveries are
acknowledged only after the worker wrote the message to the room's encrypted
history. Restore only reads: a stored change is republished under its own
operation ID and Core, the admission authority, accepts, replays or refuses
it. A recipient missing from the roster is not a reason to roll it back: an add
Core has not accepted yet never lists its recipient, and an accepted add's
recipient may have left since.

The engine, though, withholds a staged change on restore when the roster given
no longer authorises every recipient of its epoch (`pendingCommit()` answers
`UnauthorisedDevice`): it is neither published nor shown. The worker therefore
keeps its own record of every change it stages (ID, signed request, added
devices) in the room's sealed marks, written right after staging; a change it
cannot record is aborted at once, and the record goes with the confirm or
abort. A withheld restore answers `withheld` with that record, and the page has
Core decide the change from its signed outcome read before anything is
published:

- accepted: restored again under the roster Core recorded with the commit of
  the epoch it produced (from the feed), then confirmed at Core's sequence; no
  recorded roster, no confirmation (`not-ready`);
- refused (recorded) or superseded (the room passed its epoch): aborted under
  Core's roster, and the room is usable again;
- unknown: the restore roster is widened only by the change's own added devices,
  and only while Core still admits each of them. The room must still be at the
  staged epoch, Core must hold this device's accepted claim of that device at
  that epoch (read first, without effect), and that claim, sent again, must be
  answered for the same device and key: Core answers it from the claim it
  holds under current admission, so a revoked device is refused and no other
  package is taken. Otherwise nothing is widened, published or aborted; the
  change stays staged and the attempt fails as retryable (`network`), until
  Core decides it (for example once the room moves on: superseded).

Without a record nothing can be decided, and the room stays closed
(`unauthorised`). Creating or joining a room rebinds the device's KDH1
record atomically with the first room write, and refuses while a device HTTP
operation is pending.

The relay room is never typed, pasted or cached. Core's discovery resolves it
from the channel UUID for a participating device; a device that is not yet a
member sees its own device ID to share with an owner or admin, and the panel
looks again until the add lands. When Core answers discovery with 503 (the
relay switched off on this server, which is the default, or briefly
unavailable), the panel shows an explicit unavailable state: it creates no
room, offers no composer, sends nothing and never falls back to the plaintext
Matrix timeline. The controller reads, opens or shows nothing
from the relay before discovery names this channel and room; a relay bound to
another channel or room is refused for the rest of the session. Room creation
keeps one operation key until Core answers, so a lost response replays; when
Core already holds a relay created for this device alone at epoch 0 and the
local group is missing, the controller creates it. KeyPackage claims keep one
operation key per claimant (membership and device), room, target and epoch in
storage, shared by every tab of that claimant, until the claim is used or Core
recorded its refusal; any other failure keeps the key so Core answers the claim
it may hold again. Two admins, or two devices of one admin, signed in to one
origin never share or settle each other's key. Each tab reads, creates and settles that slot only while it
holds the slot's Web Lock, so creation is create-if-absent across tabs, and a
tab settles the slot only while it still holds the key that tab used. A key
storage cannot keep (it throws, or drops the write), or a browser without the
Web Locks API, never gets a key: the claim is refused with `storage` before
anything is signed or sent. A settled key is settled for every tab: the
settlement is recorded in this browser's storage beside the slot (its last
eight keys) and in the page, and a slot whose key cannot be removed gets a
tombstone in its place. The slot is read again under its Web Lock before an
outcome read and right before a claim is sent, so a key another tab settled is
never read, sent or returned by a retry; a settlement nothing could keep is a
`storage` failure, never ignored.

Core answers what happened to a commit or claim from its ground truth for the
exact signed request (`readConfidentialOperation`, a signed POST that presents
that request under its operation ID, so only the device that signed it can
ask): `accepted` once a commit envelope or KeyPackage claim record holds those
bytes, `refused` with the recorded status once Core recorded a refusal of them
(at admission, such as a mute, or from the effect), or when the room passed
their epoch through a commit Core holds without accepting them. Otherwise Core
answers a uniform 404, the same for bytes it knows nothing about and for a
proof it does not take, which the adapter reads as `unknown`. The read only
reads: it carries no `Idempotency-Key`. Every answer names
the operation, the request epoch and the room's epoch, and the controller acts
only on an answer about the commit or claim it asked about, at that epoch. A
recorded refusal carries its status, never 429 (the parser refuses such an
answer). A derived `superseded` (the room passed the epoch without accepting
the request) decides only when the answer's room epoch is past the request's;
any other `superseded` keeps the change staged. A refusal of commit
bytes holds under any key; a claim refusal holds for its key. Core never
answers a commit or claim from a stored response: every POST, a retry under
the same key included, is answered from its ground truth. A claim Core
accepted whose package bytes are gone is answered `410 package-unavailable`,
never a refusal, and its slot at that epoch stays held under any key; Core
gives the same typed 410 to another claimant when the slot it would take holds
an expired claim (an inherited spent slot), and 409 while that claim is live.
Only Core's typed 410 decides anything; any other 410 (an edge's) is a network
failure that keeps the key. On the typed 410 the
controller settles its key and, within the same add, publishes a self-update
commit (the current roster, no add, no Welcome) through the `rotate` worker
operation, so the room moves to the next epoch, then claims there under a new
key. The self-update is an ordinary staged change under every commit rule (its
own UUID operation key, decided from the signed outcome read, aborted only on
Core's recorded refusal or a room past its epoch): refused or left `unknown`,
the add ends there with no claim, and an undecided one stays staged for the
next sync like any other. An add built from the spent package fails Core's epoch check. The
add keeps every spent epoch it met: a second spent slot in one add, after its
self-update or because a peer moved the head meanwhile, ends the add with
`conflict` and Retry, nothing staged. Liveness is bounded per add, not across
claimants: one add makes at most one self-update and claims at most twice
before it stops with Retry, and Core takes no lock between claimants. An
authorised admin who keeps claiming a target ahead of another can therefore
delay that other admin's add for as long as it keeps doing so, spending one of
the target's KeyPackages under its own device each time; it can never make an
add publish anything wrong. Ending such a delay is an administrative act (a
mute or a removal of that admin), not a protocol one. A claim answered with Core's registered 404 `not-found` is
final (the target is no longer active or has no package): its key is settled
and the add stops with `device-unavailable`, never `network`. An edge's 404
(no registered problem type) decides nothing. A settled claim key is never read or
used again, so an answer about it (`accepted` once its refusal was pruned and
another key's claim of the same request was accepted) is never acted on.
Refusals Core makes before it can prove
the request (an expired session, an unknown device or room), a network error,
a 5xx, 408, 429 (`operation-cap` included: Core keeps at most 64 refusals per
device and room, and past that bound gives no refusal it cannot keep) and
`idempotency-key-in-flight` record nothing, so they decide nothing.
`operation-cap` is shown as its own failure, never as `network`.

The read cursor advances only past an envelope that was fully handled, and an
add is staged only after the drain reached the relay's head with the local
group at the head epoch. The feed parser accepts only the cursor Core emits
(the last envelope, or the request on an empty page), and a terminal page
must cover the last epoch change this device confirmed. That sequence is
sealed in the room's marks before native confirms the change, so a restart
restores the watermark instead of starting from zero. The marks are bound to
the room checkpoint: they name its local-state generation, and the worker
rewrites them in the same transaction as every checkpoint write, refusing a
write whose marks do not name the checkpoint it replaces (the record of a
change just staged is the one rewrite for the same checkpoint). A missing record, or
an older authentic one put back beside a newer checkpoint, is refused with
`storage` before the room opens, so a replayed or lost watermark never
authorises an add. A terminal page that reports a head epoch older than one
the controller already saw is a lagging read, not the head. Any failure closes the
local handle, so Retry restores from IndexedDB and publishes or aborts a
staged change first; after publishing one, the room reopens over a fresh page
with the roster Core accepted for it. Publishing an epoch change drops the verification first,
whatever the POST answers; every poll then runs discovery and local
verification again, so a replaced master key or a new member removes the
verified label without a reopen.

A staged change for epoch E is published under its own operation ID. A 2xx
confirms it only when it names epoch E+1 and the SHA-256 of the staged commit
bytes (`commitSha256`). Otherwise (no answer, a refusal, or a 2xx about other
bytes) Core's answer about the staged signed request decides: `accepted`
confirms it under the same check; a refusal of that commit at epoch E aborts it
by ID, shown as `forbidden` when Core recorded a 403 (a mute or a lost
permission: Retry once allowed) and as `conflict` otherwise. A 403 Core has not
recorded (or whose outcome could not be read) is also shown as `forbidden`, and
its copy says only that nothing was sent in plaintext and that a waiting change
is decided on Retry, never that the change was not applied; `unknown`, any
other answer or an outcome that cannot be read leaves it staged, and the next
sync publishes it again under the same ID, which Core then decides. A refusal
is kept until the room passes its epoch, and an acceptance is answered from the
signed envelope for good. The ordered feed no longer decides whether a change
was accepted. A retry of an accepted commit or claim is answered under current
admission (a muted signer gets 403, nothing recorded), never with a roster Core
did not admit: without roster evidence for it (a Megolm room, or an MLS epoch
the `0004` migration carried over) the answer names no roster, and the
controller relies only on its staged commit, which `commitSha256` binds.
In the worker a
commit envelope at or below the local epoch is a replay (Core accepts one
commit per epoch), so a restart reads past applied peer commits while a later
own change is parked; a newer own commit is passed to native, which finalizes
the parked confirmation from it.

Core serves, on each commit and Welcome, the roster it accepted at that
envelope's epoch, and the controller checks the membership change against
it, so a member that was away applies several changes in order and a device
joins from an older Welcome. When Core has no accepted roster for an older change
(an epoch the `0004` migration left unaccepted), native's refusal of that
change stops the room with `catch-up-required`.
A Welcome addressed to this device at an epoch newer than its stored group
(Core admitted it again after a removal) stops the room with
`re-admission-required` right after the read-only restore: nothing of the old
group is published, read, shown or sent.

The worker keeps either stop durably before the controller treats it as final:
in one transaction the room checkpoint becomes a `KRS1` stop record at the next
generation and new marks carrying the stop are sealed for it. Every later
restore and every room operation of any tab meets the stop, and a handle
another tab still holds fails its next step. Before the controller asks the
worker to seal a stop, it keeps the stop as an obligation in this browser's
storage (per organisation, membership, device and room). A stop the worker
could not keep (the write is refused or fails) is a `storage` failure with
Retry, never a terminal state, and the obligation stays: every later open, in
any tab or after a reload, seals it first and opens nothing until that
succeeds, even over a page that no longer shows the evidence. Every poll, send
and add checks for a kept or latched stop first, before it reads the feed or
answers anything else (`not-ready` included). A controller that
is already open reads the obligation again before every transmission: each
commit, each send attempt (retries included), each attachment upload, and each
claim once the adapter holds the claim slot and signed it, right before it is
sent. A stop another tab found therefore stops it before it writes anything in
the old group. An obligation storage cannot read counts as a stop for that
attempt (`storage`), never as none. Before it is kept or sealed anywhere, a
stop is also latched in the page and announced on a `BroadcastChannel` to the
other tabs of this browser, so when neither the obligation nor the seal can be
kept, every controller of that device and room in this browser session (a
sibling, or one a remount creates) stops before it reads or publishes anything;
the latch is dropped once the worker's seal holds the stop. In that case the
controller shows the stop as its terminal state at once and publishes nothing
more; a full reload loses the latch, since nothing durable remained. A restored room
whose sealed marks carry a stop also stops before anything is published or
shown. A parked window that finishes this device's own staged change reopens
the room over a fresh page, with the roster Core accepted for that change.

Both stops are terminal. No retry can recover them, so the controller refuses
every later poll, send, add and file open before it touches the relay or the
worker, the panel stops polling and offers no Retry, composer, add, verification
refresh or pin, and a restart, or another tab, that reads a page without the
Welcome stops again from the worker's stop record. The panel names the
documented recovery: set up encryption in another browser or browser profile
(a new device of the same person and membership), then ask an owner or admin to
add it. That device joins at the head and exchanges messages; this browser's
stopped copy is left as it is.
There is no in-browser rejoin.

Each device keeps the last 200 delivered or sent messages (at most 1 MiB) in
an AES-GCM record under a non-extractable key derived in the worker from the
device vault seed, bound to the owner, workspace, member, device and room.
Retention drops the oldest other items: the incoming item is always written
before it is acknowledged, even when it is older than everything stored. A
refused write of the device's own sent message is shown on that message. A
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
encrypted history without re-delivery, a stored add whose target Core no longer
admits kept staged (withheld, nothing widened or published) and published once
the target is admitted again, one whose response was lost republished and confirmed, abort
on a relay conflict, a refused envelope read again, an ingest answered
`Conflict` finishing the staged change before reading again, the page budget refusing an
add, the post-add badge reset, a member and a joiner catching up across two adds with
them, a restart past an applied peer commit while an own change is parked, a
lost answer confirmed from Core's recorded outcome without a second POST, a
pruned outcome confirmed from the signed envelope, a change Core accepted
before its recipient left confirmed, a change superseded by another member's
commit aborted and the member added from the new epoch, a stored change Core
refused (404) aborted, a change kept staged while Core answers `unknown` (POST
never received, outcome unreadable) and decided when published again, a change
kept staged on an in-flight or unregistered 409, a 401, 403 or unregistered 404
from before Core records anything deciding nothing, a recorded refusal whose
outcome read failed aborted on the next sync, a lagging read reporting an older
head never authorising an add, the confirmed-sequence watermark kept across a
restart, replayed or missing marks refused before the room opens and a
checkpoint write over replayed marks refused, a claim key kept on uncertain
answers (401 and 403 included) and a claim refused without durable storage, a
real MLS removal and re-admission stopping for good across a stale poll, a
restart and a second tab holding the old group open, without publishing the
old group's staged change, `catch-up-required` for a migrated room stopping for
good across a restart, both recovered by a second device of the same person and
membership exchanging messages, the
label dropped for an unconfirmed add and a replaced master key, a stale
terminal page refusing an add, a 404 claim key retired, a muted commit aborted
only on Core's recorded 403 of its bytes (also after an unreadable outcome and
an unmute) and recovered by Retry, a muted claim's key retired, a 2xx or an
outcome about other bytes, another operation or another request epoch
confirming or aborting nothing, a claim whose package expired (410 at its
epoch) settled, a self-update published and the device claimed and added at
the next epoch within the same add, with the joiner reading the room (a second
spent claim after the one self-update ending it with Retry), a second spent
slot after a peer moved the head ending the add with `conflict` and no
self-update while an untyped 410 settles nothing and moves nothing, a commit
answer without a roster confirmed from the staged commit, a stop latched in the
page reaching a replacement controller after both the obligation and the seal
failed and a stop announced by another tab stopping a claim, an unreadable
obligation (reported or thrown) refusing every claim and send, a stop found
before a send retry, after the claim slot and signature, and before an
attachment upload sending nothing, a self-update
refused on Core's record aborted and one left `unknown` kept staged, neither
followed by a claim, the staged one published on the next sync and the claim
made only by the next add, a final claim 404
(a revoked target, or no package) settling the key and stopping with
`device-unavailable` without an outcome read while an edge's 404 keeps it, a derived `superseded` that names
the staged epoch as the room's keeping the change staged, a lost claim answer
read as `superseded` settling the key only once the answer names a room past
the claim's epoch, an open controller sealing a stop another tab could not seal
before its next claim, commit or send and publishing nothing, a stop whose obligation and seal both failed shown as
terminal with nothing more read or published, a mute walked end to end (recorded refusal, `forbidden` and
aborted, fresh bytes accepted after the unmute, the old bytes refused again), a
change kept staged on `429 operation-cap` (shown as `operation-cap`) and the same bytes accepted on Retry,
a withheld add whose revoked target Core decided (superseded) aborted without a
POST and the room usable again, one Core cannot decide kept staged with every
restore naming only Core's roster, no package claimed to decide a change this
device holds no claim for, an accepted add restored under the roster Core
recorded for its epoch and confirmed,
a failed halt that opens nothing over a later page
without the newer Welcome and is sealed by a reload, an older incoming message kept in a full history, binding
before any read, an interrupted creation finished, files refused while off,
attachment descriptor and size forgery refusal, and refusal while a device HTTP
operation is pending. `ConfidentialChannelPanel.test.tsx` covers the locked,
resolving, not-a-member, create-retry, existing-room, awaiting-Welcome, pinned
and unpinned, unverified, rekey and wrong-channel states, with a facade that
turns `busy` during every request, an identity request retried after a busy
refusal, the controller kept open through StrictMode, an unsaved own message,
a claim refused when storage cannot keep its key, a settled claim key never
read or used again (even once Core would answer it accepted), one claim key shared across
tabs and settled only by its holder, claim keys kept apart for two admins in
one origin, a claim outcome read presenting the claim signed again (and no
read from a page that never claimed), the halt obligation kept per device and
room and read as unreadable when storage throws, a discovery 503 shown as the
explicit unavailable state with no create, composer or send, a settled key
never reused by another page (even written back) and replaced by a tombstone
when it cannot be removed, a settlement nothing could keep failing as `storage`
with the key never returned again, a claim never sent when another page settled
its key during signing or when its caller's last check refuses, a re-admission stopping for good without Retry, composer, add,
verification refresh, pin or further polling, a re-admission stop the worker
could not keep shown as `storage` with Retry, and `catch-up-required` without
Retry and sealed in the worker. `confidential-room-http.test.ts` checks that
only a refusal Core replayed is marked as such, and that an operation outcome
is read as this device at the operation's epoch and bound to the operation ID
asked about, keeps the room epoch (a non-integer or negative one refused), refuses a 429 as
a recorded refusal and
refuses a `superseded` whose room epoch is not past the request's, and reads a
commit answer without `deviceIds` as naming no roster.
`confidential-room-protocol.test.ts` checks the `rotate` self-update request.

Status: Deferred — sealed files in the panel (worker-side `File` reads and the
active-file preflight), an in-browser rejoin after a re-admission and
cleanup of a stopped room's local state, Megolm and rooms above the MLS member bound,
outgoing-send recovery across reloads, device removal and rotation UI, the
Matrix room actor, real Core/Synapse interoperability and release
qualification.
