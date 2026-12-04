# Room epoch secret handoff

Status: Implemented worker-only composition and deterministic/native WASM evidence; production room host orchestration and browser qualification remain deferred.

## Authority and labels

`createRoomEpochHandoff` lives exclusively in a worker import graph. The trusted room host passes
its live `BrowserConfidentialRoom`, the same room ID used at native construction, and the
organisation/workspace scope key from that trusted construction context. This is a
composition seam, not public admission authority: it neither constructs a room nor validates a
caller-supplied actor. Native `exportSecret` enforces live roster authority and refuses pending
unconfirmed commits. Its closed labels are `kodera-docs-collab-v1` for KDE1 and
`kodera-livekit-media-v1` for SFrame v1. The native RFC 9420 exporter binds organisation, room and
current epoch. KDE1 additionally derives keys bound to workspace/document; SFrame additionally
binds room, epoch, sender, generation, track kind and ratchet step. No native ABI change is needed.

`provisionRoomEpochHandoff` in `device.worker.ts` registers handoffs for worker shutdown and
unregisters on every internal or explicit room close. The
current device dispatcher has no room construction/feed/commit RPC. A future trusted room host
must create this handle after room creation/join/restore, transfer the returned consumer ports
straight to the dedicated crypto workers and await `ready()` during startup. After each confirmed
local or accepted remote epoch change, it must promptly await `publish(memberRemoved)` without
waiting for new consumers to start. It must close the handle before
roster revocation, rollback, restore, or room retirement. `memberRemoved` must come from the
validated membership change, not from untrusted UI metadata. Do not retain a handle across a
room replacement or expose its native actor to the main thread. No main-thread key/export RPC
has been added.

## Port protocol

Each consumer gets a separate `MessageChannel`; the producer retains port 1, and port 2 is
transferred to that worker. The main thread can route ports and public contexts, but handles no
secret-bearing messages. No secret is queued at attach: the consumer worker starts its handler
and sends `hello` before the producer exports or starts the installation timeout. Only trusted
worker composition may attach a port. Hello is a readiness signal, not peer authentication; a
main thread that intercepts a port and impersonates the worker is outside this custody guarantee.
Attachment starts a separate 30-second hello deadline. Expiry retires only that consumer and
rejects its pending readiness barrier; no secret has been exported. A hello arriving after native
epoch advancement also retires only that consumer, which must attach anew with the current
context after publication. Neither case closes the room or prevents the host from publishing.

| Direction           | Message                                                        | Meaning                                                          |
| ------------------- | -------------------------------------------------------------- | ---------------------------------------------------------------- |
| Consumer → producer | `{ kind: 'hello' }`                                            | Worker handler ready; permits initial export                     |
| Producer → consumer | `{ kind: 'epoch-key', context, secret }`                       | First 32-byte export; media includes `protocol: 'sframe-v1'`     |
| Producer → consumer | `{ kind: 'rotate-epoch-key', context, secret, memberRemoved }` | Strictly greater epoch, same bound consumer context              |
| Consumer → producer | `{ kind: 'epoch-installed', epoch }`                           | Installation completed; exactly one acknowledgement per delivery |
| Producer → consumer | `{ kind: 'revoke' }`                                           | Final retirement; closes and purges the worker session           |
| Consumer → producer | `{ kind: 'closed' }`                                           | Final retirement of this consumer only                           |

Collaboration context is `{ scopeKey, documentId, epoch, senderClientId }`; media context is
`{ roomId, epoch, participantIdentity }`. Context descriptors, bounds and epoch integers are
validated before export. Media room ID and collaboration scope key must match the host bindings.
The host authorizes document IDs before attachment; they are also bound into KDE1 subkeys.
Ports accept no arbitrary label, secret request, transport URL, or grace extension. At most 32
live consumers may attach. Normal consumer retirement removes only that port and withdraws it
from any initial or rotation installation barrier. Remaining documents and media keep their keys
and can rotate; new consumers can replace retired ones.

A missing installation acknowledgement times out 10 seconds after delivery following hello.
Missing, duplicate, stale or malformed acknowledgements and transfer failures retire only the
affected consumer and reject that installation barrier with a fixed consumer-refusal error.
Other deliveries still run, and the room stays usable. Publication waits for every delivery to
settle before reporting a consumer refusal and releasing its serialization barrier. Native exporter refusal or a changed native
epoch during publication retires the room because its authority snapshot is no longer sound.
Consumer close, frame refusal, and local attach validation do not revoke other ports. Clients
wait for worker close acknowledgement before termination (bounded by a 1-second fallback), so
the worker can notify the producer. If a worker dies abruptly, the next missing ACK retires only
that port. Once native advances, `publish` immediately retires any consumer missing hello or
awaiting an earlier installation ACK and sends the new epoch to responsive consumers. A silent
or slow startup cannot veto rotation, including member removal. Consumers that stall during
rotation are revoked at the 10-second ACK deadline; responsive consumers install immediately.
`publish` refuses concurrent publication with `Room epoch handoff publication in progress.` and
premature publication before native advancement while startup remains incomplete with
`Room epoch handoff consumers not ready.` Both refusals leave the room active. Hosts serialize
native commits/publication. A consumer refusal from `ready()` is local: the host may await
`ready()` again for the remaining consumers and must still publish any confirmed epoch. `ready()`
re-snapshots after awaits so consumers attached during startup are included. Attach during an
active publication is refused without closing the room. Rollback, duplicate epochs and native
authority failures still close the handoff.

The producer makes one exactly sized transfer allocation, erases the WASM-to-JS export, then
transfers/detaches the allocation. Untransferred buffers are wiped on failure. Consumers copy
and immediately wipe received storage, then wipe temporary copies after installation/rotation.
No raw native exception or key data is forwarded through public control ports. Acknowledgements
and public `ready` / `epoch-rotated` / `closed` messages contain no key material. Managed runtime
copies and nonextractable WebCrypto key reclamation cannot be synchronously guaranteed.

## Rollover and refusal

KDE1 and SFrame seal only with the installed current epoch. They retain at most one previous
receive epoch for 2000 ms on a routine rotation, including its replay state. A subsequent rotation
purges the older retained epoch; `memberRemoved: true` purges all previous epochs immediately
when installed. Grace expiry is checked again after asynchronous decrypt, as well as by a purge
timer. No historical key can be selected for sending. In-flight KDE1 sends whose epoch changes
before completion are discarded. Unknown epochs never trigger export, fallback or key guessing;
a worker host returns `{ kind: 'dropped', id, code }` for unavailable epochs or work invalidated
by rotation/removal/expiry. The public client rejects only that operation with
`CollabFrameDroppedError` (`epoch-unavailable` or `epoch-changed`), stays active, drains its queue,
and can process subsequent current-epoch frames. In-flight opens can finish within the retained
slot's grace, but purged/expired plaintext is erased. Malformed current-epoch envelopes, replay,
authentication failure and revoked session authority remain fatal to that consumer. They do not
retire other documents or media.

KDE1 clients report their installed epoch through a getter. Existing confidential Pages sessions
remain bound to their granted epoch and quarantine on an authority mismatch. A typed frame drop
with still-matching live grant authority is ignored by the Pages send/open/checkpoint paths;
an actual epoch mismatch still retires that Pages consumer alone. A room controller
must obtain a new matching relay grant/session after rotation; this worker capability does not
silently update an existing server grant. The 2000 ms receive window is a cryptographic capability,
not a claim that the current collaboration relay accepts old-epoch submissions.

## Evidence

`collab-crypto-handoff.worker.test.ts` exercises real MessageChannels, detached transfer buffers,
erased native outputs, fixed labels, KDE1/SFrame worker frames and rollover, exact ACKs, native
refusal sanitization, rollback/duplicate epochs, context rejection, transfer failure and retirement.
`collab-crypto.worker.test.ts` covers receive retention, eviction, replay, unknown epochs and
crypto completion races. Handoff tests pause encrypt/decrypt across rotation through actual host
ports, covering routine retention, removal, expiry, early next-epoch frames, and later successful
operations. They also prove SFrame continues after a Pages consumer closes, dynamic readiness,
publication misuse, pre-hello custody and its separate bounded deadline, late hello after native
advancement, member-removal publication despite silent/slow startup, full settlement after an
early delivery failure, bounded rotation retirement, and internal-close notification.
`media-crypto.worker.test.ts` includes grace expiry during decrypt.
The real WASM three-peer test in `wasm-room-and-backup.test.ts` provisions KDE1 and SFrame from
native room exports without handing secrets to the public control client.
