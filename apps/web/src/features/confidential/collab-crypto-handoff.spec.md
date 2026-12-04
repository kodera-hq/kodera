# Room epoch secret handoff

Status: Implemented worker-only composition and deterministic/native WASM evidence; production room host orchestration and browser qualification remain deferred.

## Authority and labels

`createRoomEpochHandoff` lives exclusively in a worker import graph. The trusted room host passes
its live `BrowserConfidentialRoom` and the same room ID used at native construction. This is a
composition seam, not public admission authority: it neither constructs a room nor validates a
caller-supplied actor. Native `exportSecret` enforces live roster authority and refuses pending
unconfirmed commits. Its closed labels are `kodera-docs-collab-v1` for KDE1 and
`kodera-livekit-media-v1` for SFrame v1. The native RFC 9420 exporter binds organisation, room and
current epoch. KDE1 additionally derives keys bound to workspace/document; SFrame additionally
binds room, epoch, sender, generation, track kind and ratchet step. No native ABI change is needed.

`provisionRoomEpochHandoff` in `device.worker.ts` registers handoffs for worker shutdown. The
current device dispatcher has no room construction/feed/commit RPC. A future trusted room host
must create this handle after room creation/join/restore, transfer the returned consumer ports
straight to the dedicated crypto workers, await `ready()`, and await `publish(memberRemoved)`
after each confirmed local or accepted remote epoch change. It must close the handle before
roster revocation, rollback, restore, or room retirement. `memberRemoved` must come from the
validated membership change, not from untrusted UI metadata. Do not retain a handle across a
room replacement or expose its native actor to the main thread. No main-thread key/export RPC
has been added.

## Port protocol

Each consumer gets a separate `MessageChannel`; the producer retains port 1, and port 2 is
transferred to that worker. The main thread can route ports and public contexts, but handles no
secret-bearing messages. Only trusted worker composition may attach a port. A main thread that
intercepts a port before transfer is outside this custody guarantee.

| Direction           | Message                                                        | Meaning                                                          |
| ------------------- | -------------------------------------------------------------- | ---------------------------------------------------------------- |
| Producer → consumer | `{ kind: 'epoch-key', context, secret }`                       | First 32-byte export; media includes `protocol: 'sframe-v1'`     |
| Producer → consumer | `{ kind: 'rotate-epoch-key', context, secret, memberRemoved }` | Strictly greater epoch, same bound consumer context              |
| Consumer → producer | `{ kind: 'epoch-installed', epoch }`                           | Installation completed; exactly one acknowledgement per delivery |
| Producer → consumer | `{ kind: 'revoke' }`                                           | Final retirement; closes and purges the worker session           |
| Consumer → producer | `{ kind: 'closed' }`                                           | Final retirement; closes all room handoffs                       |

Collaboration context is `{ scopeKey, documentId, epoch, senderClientId }`; media context is
`{ roomId, epoch, participantIdentity }`. Context descriptors, bounds and epoch integers are
validated before export. Media room ID must match the host binding. Ports accept no arbitrary
label, secret request, transport URL, or grace extension. At most 32 consumers may attach. A
missing installation acknowledgement times out after 10 seconds. Duplicate, stale or malformed
acknowledgements, exporter refusal, transfer failure, and consumer retirement close every
consumer for that room. `publish` refuses concurrent publication or publication before initial
acknowledgements; hosts serialize the room lifecycle and await `ready()` first.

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
a frame failure over the worker host closes the session and retires the handoff.

KDE1 clients report their installed epoch through a getter. Existing confidential Pages sessions
remain bound to their granted epoch and quarantine on an authority mismatch. A room controller
must obtain a new matching relay grant/session after rotation; this worker capability does not
silently update an existing server grant. The 2000 ms receive window is a cryptographic capability,
not a claim that the current collaboration relay accepts old-epoch submissions.

## Evidence

`collab-crypto-handoff.worker.test.ts` exercises real MessageChannels, detached transfer buffers,
erased native outputs, fixed labels, KDE1/SFrame worker frames and rollover, exact ACKs, native
refusal sanitization, rollback/duplicate epochs, context rejection, transfer failure and retirement.
`collab-crypto.worker.test.ts` covers receive retention, eviction, replay, unknown epochs and
crypto completion races. `media-crypto.worker.test.ts` includes grace expiry during decrypt.
The real WASM three-peer test in `wasm-room-and-backup.test.ts` provisions KDE1 and SFrame from
native room exports without handing secrets to the public control client.
