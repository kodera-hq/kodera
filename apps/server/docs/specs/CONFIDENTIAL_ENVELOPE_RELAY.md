# Confidential envelope relay

Status: Partially implemented

This specification extends the primitives in SRV-ADR-0026. It does not qualify browser/native
interoperability or enable a confidential-room badge. The server relays opaque cryptographic
objects; clients retain responsibility for authenticating MLS/Megolm protocol messages and
verifying admitted device identities.

## Scope and authority

The `/api/v1/organisations/{organisation_id}/confidential/...` routes require a verified customer
token, an enabled persisted identity, an active accepted membership in the exact organisation,
and current workspace/channel authority. Staff and cross-organisation requests fail closed.
The customer route graph mounts the adapter. The operator gate defaults to disabled. While it is
disabled, every route under `/api/v1/organisations/{organisation_id}/confidential/` returns the
same `503 service-unavailable`, from `ConfidentialGateMiddleware` at the edge
(`apps/e2ee/api/gate.py`). That covers every relay operation, the signed outcome read, discovery,
verification bundles and key backups. The answer comes before bearer verification, the mutation bucket's charge, the
guest-scope middleware and any view, so nothing is authenticated, charged, read or kept. Each
view also refuses on its own.
No token-supplied role or caller-supplied membership identifier grants authority.

Self-retirement requires current room visibility and a valid device proof. It remains available
while publication is muted, denied or archived. Retiring another device also requires current
publication authority and an administrator role.

Devices belong to the resolved membership and hold an immutable Ed25519 signing public key.
Registration requires proof of possession over a versioned canonical organisation/member/device
transcript. KeyPackages are opaque, bounded, expiring, signed by that registered device, and
consumed once under a transactional claim. Clients must additionally validate the MLS package,
its protocol credential and its expected device key before admission. Server authentication or
proof of possession alone is not out-of-band identity verification or hardware attestation.

Permanent device revocation discards every remaining package payload, including claimed packages.
Immutable claim/reference metadata remains inventoried for account erasure and controller-owned
retention; account cleanup revokes devices and discards bytes, while organisation erasure removes
the metadata rows. Removing
bytes does not revive authority: the database permits only monotonic payload removal with all
claim/binding fields unchanged, without waiting on a foreign claimant's erasure fence after a
workspace lock. Expired packages are discarded on subsequent owned directory activity; a claim
discards the target's expired payloads inside its own transaction, an accepted commit discards
expired or superseded claimed payloads, and the admission of other room requests does too. There
is no background TTL worker in this increment, so inactive rooms still require the existing
erasure/operator policy.

Claim and retirement requests carry a required signed current epoch. A proof captured for an
older epoch cannot execute again with a fresh Idempotency-Key. A claim retry is never replayed
from a stored response: it is answered again from what Core holds (below). Each
target/room/epoch accepts one claim, enforced by both the serialized service and a database
uniqueness constraint, including after payload removal; an expired or discarded claim keeps its
slot. Expired or discarded claim metadata cannot authorize an added device: the claimer
publishes a self-update commit (its current roster, no proposals and no welcome) so the room
moves to the next epoch, then makes a fresh claim at that epoch. An add built at the earlier
epoch then fails the epoch check.

The relay binds an explicit room to one existing text channel; it never upgrades the channel's
ordinary Matrix room in place. Only an administrator with current channel visibility may create
that relay. It begins with the creator's admitted device. Membership admission uses current
Core channel visibility plus an explicit device roster; a roster itself is not an authority
grant. Removed or disabled devices cannot publish, claim, receive or replay disclosed state.

## Protocol state

Each room stores the selected algorithm, current epoch and admitted device roster. Bounded
Welcome, Commit and Application envelopes contain binary ciphertext plus explicit routing
metadata. Application storage stops at 4,096 total envelopes. A separate bounded reserve permits
Commit/Welcome control frames up to 4,225 total envelopes so reaching application capacity does
not immediately prevent eviction. The reserve is finite; reaching its hard ceiling refuses
further writes rather than allowing unbounded retention. There is no automatic log rollover.
There is no body, formatted body, decrypted text, searchable document, media key or
private device key column. Unknown JSON fields and duplicate JSON keys are refused before
service execution. Accepted envelopes never pass through the ordinary document/search pipeline.

Room state transitions and claims serialize against the workspace, organisation authority and
room fences. Busy privacy advisory fences and conflicting organisation-authority row locks
return a transient refusal rather than wait while holding locks needed by an erasure cutoff.
Application envelopes must name the current epoch and are refused while any
admitted group leaf has lost current Core visibility or device authority. Removal immediately
retires that admission and blocks application publication until a signed next-epoch Commit
records the reduced roster. The server cannot validate the opaque MLS commit internally;
every client must validate its cryptographic commit and compare the resulting leaf roster
against the trusted admission boundary before switching message/media keys. A malformed commit
cannot make a conforming client accept an unauthorised leaf or emit old media keys.
When the feed serves a Commit or Welcome, it adds the roster Core accepted at that envelope's
epoch (device IDs with their signing keys), so a client that was away validates each change
against the members of its own epoch rather than the head roster. Only a roster bound to an
accepted commit is served: the `MlsRoomEpoch` row was written by `accept_epoch` in the commit's
own transaction (`accepted`), its commit sequence and SHA-256 digest match the stored commit
envelope, and every listed device still has a signing key. Rows the `0002` migration backfilled
from participant history are marked not accepted (`0004`) and never served; nothing is
reconstructed. Otherwise the roster is omitted and the client stops with `catch-up-required`, a
terminal state whose documented recovery is a new device added at the head.

An atomic compare-and-swap on `(room, epoch)` prevents concurrent commits from both advancing
one epoch. Welcome delivery is recipient-device scoped; ordinary application delivery is
current-roster scoped. New members do not gain pre-admission ciphertext history merely because
they joined the channel. Pagination has explicit bounds and stable ordering. Capacity refusal
must not delete history implicitly.

## Persistence, privacy and operational boundaries

Database constraints reject cross-organisation/channel/device associations, malformed epochs
and unbounded binary values. API role grants remain table/column scoped. Organisation/account
erasure fences, inventory and purge paths must cover every new stored association before the
relay routes can be published. Audit records include identifiers and enumerated actions only;
neither ciphertext nor package material nor signatures enter request logs or audit metadata.
The account inventory's `directory_packages` counts all retained package metadata rows; the
`e2ee_directory_packages_discarded` purge count measures payloads actually removed. These are
different obligations, so an already discarded row remains inventoried with a zero payload-purge
count. Payload discard updates `updated_at` without rewriting immutable claim history.

Relay privacy hooks install after the Enterprise and proximity replacements of Core functions.
Downgrade checks retained relay rows and durable erasure inventory/count markers before removing
any protection. Existing obligations prevent that downgrade even after their payloads are purged.

Idempotent retries of the other relay writes recheck current authority before replaying a
stored response. A replayed answer, a refusal included, carries `Idempotency-Replayed: true`; a
refusal from authentication or authorisation, which run before the idempotency store, never does.
Epoch commits and package claims never pass through the replay store (below). A different
claimant cannot consume the same package. Raw request bodies are neither logged nor retained in
the idempotency store.

Epoch commits and KeyPackage claims also have a durable outcome that outlives the 24-hour replay
window (`confidential.RelayOperation`, `readConfidentialOperation`, contract 0.73.0):

- Their `Idempotency-Key` is the operation ID and must be a canonical lower-case UUID. It is
  checked first: a missing, malformed or non-canonical key is refused with 400 before any
  authorisation, lock or write.
- Nothing about them is kept in the 24-hour replay store. Every attempt, a retry under the same
  key included, runs once: Core admits the request (device, participation, designation, mute and
  permission), applies it and records a refusal in one transaction, so no admission write (the
  rekey barrier, a package discard) is kept unless that transaction commits. A refusal found at
  admission is recorded like a refusal by the effect.
- Participation is checked before anything else about the room, and before any fence that
  depends on the room's participants: a device that is not an active participant gets the
  uniform 404 `not-found`, nothing is recorded, and the answer (status, body and headers) does
  not differ between an existing room and an absent one, with the refusal cap, or while another
  participant's privacy fence is held.
- Each key names one signed request. The first request Core decides under a key, accepted or
  refused, binds the key to that request's SHA-256 in `RelayOperation` (an acceptance is a row
  without a refusal status: never pruned, erased with the device's rows). Another request under
  a bound key is refused with 422 without any effect, and is not recorded over the binding; the
  read answers it as refused with status 422. Rows of `RelayOperation` are written only inside
  the relay's own decision context: any other transaction that tries is refused.
- Acceptance is never stored as an outcome row. A commit is accepted exactly when the room holds
  a commit envelope for the next epoch from the same device with the same MLS ciphertext; the
  outer Ed25519 signature is not part of that identity, so the same MLS commit signed again (a
  roster listed in another order) reads as the same accepted commit. A claim is accepted exactly
  when the KeyPackage's claim record names this device, target and epoch. Both outlive any
  refusal record and the package bytes. An accepted request published again is answered under
  current admission: a signer or claimant no longer allowed to write (a mute, a lost
  permission) gets 403 and nothing is recorded; otherwise the answer runs no effect and no
  package maintenance. An accepted commit is answered with the SHA-256 of its ciphertext
  (`commitSha256`) and the roster Core recorded as accepted for that epoch in an MLS room;
  without that evidence (a Megolm room, whose rosters Core does not record, or an MLS epoch the
  `0004` migration carried over unaccepted) the answer names no roster, and never the one the
  presented request names. An accepted claim is answered again under any key with the same
  package while its bytes are held and the room is at its epoch. If the target is no longer an
  active device, an accepted claim gets a final 404 `not-found` at any epoch: the client
  settles the claim and stops the add. Otherwise, once the bytes are gone (a later epoch or
  expiry) the same request gets 410 `package-unavailable`, never a refusal. An expired claim
  keeps its slot: a new claim at the same epoch, by the same claimant or another, gets 410
  `package-unavailable` (recorded for the new key), while a live claim of another claimant
  gets 409. On the typed 410 the claimer publishes a self-update commit and claims at the next
  epoch. Liveness is bounded per add, not across claimants: Core takes no lock between them, so
  an authorised admin who keeps claiming a target ahead of another can delay that other admin's
  adds for as long as it keeps doing so (each time spending one of the target's packages under
  its own device); it cannot make an add accept anything wrong, and ending the delay is an
  administrative act.
- A refusal, by the effect or at admission (a mute or a lost permission, once the request's
  device proof verifies), is recorded with the epoch the signed request names and the SHA-256 of
  its signature. A commit refusal is final for those signed bytes under any key: the same bytes
  under another key are refused again and recorded for that key. A claim refusal is final for
  its key; a claim never changes the group, so a new key may claim once a package exists.
  Nothing is recorded for a request whose epoch the room has passed (the epoch check refuses it
  for good) or for a request Core already accepted. When a recorded refusal is answered again,
  any rekey barrier that attempt observed (an inactive participant) is kept, so the refusal's
  replay never rolls back an observed barrier. Past 64 refusals for one device in one room a
  refusal cannot be kept, so it is not given: Core answers the retryable 429 `operation-cap`,
  and the transaction rolls back, so nothing that attempt observed or wrote is kept and the same
  request under the same key runs again later and may be accepted then.
- `readConfidentialOperation` is a POST that only reads and is never replayed. Its body is
  `{"operation", "request"}`: the exact signed request the device sent under that operation ID.
  Core checks the request's device proof as for the relay POST, so only the device that holds
  the request can ask; a sibling device of the same member signs only as itself. The read has
  no side effects: it consumes no nonce or replay entry, writes no row or counter, and the proof
  has no freshness window, so the same body reads the same answer later. It takes no
  `Idempotency-Key` (`x-kodera-read-only`), and its body shape is refused by the relay POSTs as
  theirs is by it; an `operation` or `request` of the wrong type is a 400, an unknown operation
  name a 422. The read takes no lock and writes nothing, the rekey barrier included: no privacy
  fence, no workspace, organisation or room row lock and nothing taken `NOWAIT`, so it never
  waits on a writer and never answers 503 for one. It can be repeated at any time and reads
  committed state only. It is historical: `accepted` holds whatever the caller may do now, while
  the POST applies current admission. The answers are:
  - `accepted`: Core accepted those signed bytes (commit) or that claim, under any key;
  - `refused` (`reason: refused`): a recorded refusal of those bytes (commit) or of this key (claim);
  - `refused` (`reason: superseded`): nothing accepted and the room has passed the request's
    epoch through a commit Core holds for the next epoch, so it can never be accepted;
  - otherwise a uniform 404 `not-found`: nothing is known about those bytes for this device
    (nothing recorded and the room at or before the request's epoch, or the commit that passed
    it missing), the request is another device's, or its device proof is missing, bad or
    foreign. The proof is checked before any lookup, so the answer never depends on whether the
    operation exists. Publishing the same request again under the same key decides it.
- The feed never serves a request signature or a signed request: an envelope item carries its
  ID, kind, epochs, sequence, sender, ciphertext and the accepted roster only. A sibling device
  can therefore not present another device's signed request, and replaying a captured read
  reveals only that device's own outcome to the same bearer. Only an organisation purge deletes
  relay envelopes, and it deletes the room with them; no retention, expiry or compaction job does.
- A refusal is kept while its request could still be accepted. Each accepted commit prunes the
  room's refusals whose request names an epoch the room has passed, through
  `confidential_prune_relay_operations`; the API role holds no `DELETE` on the table, and the
  database refuses to delete a refusal whose request could still succeed. A key whose refused
  commit was pruned may later read `accepted` when another signed request carrying the same MLS
  commit was accepted under another key; a client treats a key it has settled (accepted or
  refused) as terminal and never reads or acts on it again.
- Rows hold identifiers and digests only: no roster, target, KeyPackage or ciphertext.
  Organisation erasure deletes every row. Person erasure deletes the rows of the person's
  devices; the erased membership is refused before a late copy could be recorded, and the
  database refuses new rows for that person after the cutoff.

The outer Ed25519 request proof authorizes a server mutation; it is not a delivery signature
and is intentionally absent from ciphertext reads. Recipients authenticate the inner MLS
message or Megolm ciphertext using their locally pinned protocol state and verified sender keys.
They must check the expected room, organisation, algorithm, epoch and admitted roster before
accepting content or a new media key. HTTP authentication, routing fields and a server-supplied
public key list cannot replace that protocol verification.

## Acceptance evidence required before publication

1. Real PostgreSQL tests exercise device ownership and proof-of-possession refusal, malformed
   package/signature bounds, single-use concurrent claims, foreign-tenant denial and revoked
   identity/membership/device denial.
2. Room tests exercise administrator creation, current channel visibility, explicit device
   admission, next-epoch compare-and-swap, Welcome recipient isolation, application epoch
   refusal, removal gating and current-authority checks before response replay.
3. A real encrypted sentinel payload is persisted and relayed unchanged; the plaintext sentinel
   is absent from every stored field, searchable index, audit row and idempotent response.
   Plaintext body/unknown fields are rejected and leave no envelope row behind.
4. Direct SQL mutations prove binary bounds and cross-tenant constraints; API-role tests prove
   exact privileges. Organisation and person erasure tests prove cutoff/purge coverage.
5. Dedicated OpenAPI operations, scope declarations, authz documentation, version policy,
   served-operation inventory and canonical contract copies agree at the exact PR head.

Status: Planned — real Synapse room provisioning, browser IndexedDB/WebCrypto persistence,
native device bridge, verified participant UX and LiveKit encoded-frame transforms remain
separate release gates. A passing relay suite cannot certify those integrations.

## Planned client and media integration

The Rust core provides protocol operations, a scoped media exporter and device seal/restore
primitives. Browser bindings expose a device actor with a generated-WASM component proof;
complete durable group coordinators,
generated Swift/Kotlin bindings and a connected LiveKit key provider remain planned.
The web dependency is pinned to `livekit-client` 2.24.0. Current upstream examples must be checked
against that exact SDK before choosing option names or rotation behavior.

The client coordinator must own one durable record per `(issuer, organisation, membership,
device, room, algorithm)`. A monotonic accepted epoch, processed relay sequence, pending signed
operation and OpenMLS storage transaction must move together. A timeout after an epoch commit
requires replay/reconciliation of that same operation before another commit; recreating a group
at epoch zero, reusing consumed packages or trusting a server epoch without processing the
authenticated protocol Commit is forbidden. Restart tests must demonstrate that rollback,
reordering and duplicate delivery cannot reset protocol replay protection.

| Coordinator state | Permitted behavior | Transition evidence |
|---|---|---|
| Locked | No text send, media capture publication or exported key | Local device unlock and current persisted Core authority |
| Joining | Claim or receive the intended device's Welcome; no media publication | Authenticated protocol Welcome, expected identity and exact admitted roster |
| Ready | Protocol-encrypted text and encrypted local media | Accepted persisted epoch, current roster and initialized media transform |
| Rekeying | Pause publication and refuse old exporter reuse | Authenticated next Commit and persisted new epoch before installing its media key |
| Revoked or failed | Unpublish/disconnect; clear pending key references; deny fallback | Explicit fresh authorized admission through a separate allowed transition |

Browser persistence needs a reviewed OpenMLS provider adapter and restart-safe storage, whether
implemented through a qualified Rust/Wasm boundary or another interoperable supported engine.
IndexedDB may hold encrypted protocol state. Its wrapping key should use the browser's
non-extractable WebCrypto key mechanism, with authenticated scope/version metadata. This protects
stored material at rest; code executing within the application origin can still invoke that key.
No claim of browser hardware binding or protection from an active origin compromise follows.
Do not serialize private state into localStorage, URLs, analytics or error reports.

Native clients need a generated, versioned Rust bridge with bounded byte inputs and explicit
error results. Persist wrapped protocol state using the platform Keychain or Android Keystore
boundary, and bind restored state to the exact account/device scope. Desktop needs an equivalent
OS credential-store adapter before durable encryption is enabled. Logout, account removal,
device revocation and storage failure must invalidate restored admission and publication. Tests
must cover process termination between storage and relay acknowledgement on every platform.

LiveKit's [encryption guide](https://docs.livekit.io/transport/encryption/start/) describes a web
worker and a custom key provider for MLS/Megolm rotation. The proposed adapter installs only
`OpenMlsSession::export_media_key()` from an accepted current session into the media SDK's key
provider. It never sends that key to Core, the tenant agent, the SFU or a signaling token. The
frame format, key indices and decryption grace window must use the pinned SDK's supported
interoperable behavior, tested across clients; they must not introduce another cryptographic
format. A failed worker, unsupported encoded transforms, rejected Commit or key installation
error blocks publication. It must never turn encryption off while keeping tracks connected.

Each participant must enable the media transform. SDK capability alone does not prove all
participants are encrypted. The acceptance run must connect independently launched clients,
exchange encrypted audio/video, rotate after removal, prove the removed device cannot decrypt
new frames, and prove failure paths emit no clear media. Record media-frame observations at the
SFU boundary without retaining plaintext or keys. LiveKit's
[coverage documentation](https://docs.livekit.io/transport/encryption/) distinguishes encrypted
content from visible signaling/API metadata; that metadata boundary must be shown in user copy.

Device proof of possession and a Core roster authenticate transport authority. They cannot
establish that the server has supplied the intended human's key. A confidential-room status
requires a separate usable identity-verification flow, persistent verification fingerprints,
explicit changed-key handling and cross-client negative tests. No automatic verified badge or
fallback to ordinary Matrix/plaintext transport is part of this increment.

## Planned integration sequence and source boundaries

1. **Qualify the relay.** Keep ownership in `apps/server/apps/e2ee`, the canonical Core contract
   and generated API consumers. Run the real PostgreSQL HTTP, exact-role, concurrency and
   privacy suites, preserving proximity orgs0033, extensions0012 and the full legacy privacy suite.
   Canonical consumer generation and hosted qualification gate publication; the operator gate
   remains disabled by default.
2. **Make protocol state durable.** Extend `packages/kodera-rs/src/mls_engine.rs` and its provider
   boundary with atomic persistent storage, explicit transcript-signing support and bounded
   generated platform bindings. Restart and rollback tests must precede any UI integration.
   Keep `megolm_engine.rs` separate: authenticated pairwise session-key distribution must use
   a supported Matrix/Olm implementation; never relay a bare Megolm session key or invent a
   replacement key-wrapping protocol.
3. **Build the browser coordinator.** Add a crypto module under `apps/web/src/features/espace`
   that owns a qualified engine worker, wrapped IndexedDB state, replay reconciliation and
   account/room retirement. Route confidential text through that coordinator before connecting
   timeline or composer controls. Independently launched clients must exchange authenticated
   protocol messages and reject tampered, cross-room and stale-epoch messages after restart.
4. **Bind native coordinators.** Add client coordinators beside iOS `KoderaClient` and Android's
   existing session/client layers, backed by generated Rust bindings and platform credential
   stores. Test the same wire vectors, real process restart, logout, account switch and late
   completion after device revocation. Desktop additionally needs a running shell and an OS
   credential-store implementation; its existing preview seams do not supply them.
5. **Connect media and verification UX.** Integrate the accepted session exporter with the
   pinned LiveKit worker/key-provider boundary used by `VoiceCallDock` and native voice-call
   coordinators. Gate publication on confirmed encryption, accepted current epoch and verified
   participant identities. Run independent browser/native clients against a real SFU, observe
   encrypted frames, rotate on removal and prove no plaintext fallback. Only this evidence
   permits a user-facing confidential-room status. No earlier step qualifies that status.

## Core 0.47 source declaration

Status: Implemented behind an operator gate

The combined profile installs the model app and mounts the relay in the customer route graph.
The operator flag defaults false and refuses requests before authentication or effects while
disabled. This increment adds no verified-room discovery, client group coordinator or encrypted
media feature.

The Commit response names the actual Commit row as commitEnvelopeId and commitSequence;
headSequence can additionally include a recipient-private Welcome and must never be used
to infer the Commit marker. The UUID is canonical lowercase and non-nil, and the sequence is
a positive safe JSON integer. The no-Welcome example has head equal to Commit sequence; the
Welcome example has a later head. Current service and HTTP checks establish this relationship;
individual schema domains cannot compare two fields.
