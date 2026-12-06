# Fixed confidential-device worker

Status: Recovered implementation; unit and compilation checks pass; browser and live Core acceptance are separate gates.

The fixed factory alone transfers two endpoints and a correlation nonce to the
worker. Control commands and dispatcher work use separate channels. Neither a
nonce, a structural principal DTO, a transport response nor this protocol codec
is an authority grant. The actual private construction and dispatcher response
path remain necessary. No token enters this worker.

The worker initializes the actual generated module before ready and before any
fresh principal request. Explicit create/restore consumes one fresh observation
after opening the real selected store. Its local invocation deadline uses the
consume round trip and independent monotonic origin. After native invocation
starts, only ordinary current-operation/deadline fences apply; a later real CAS
completion is not incorrectly constrained to the five-second start window.

Each native invocation captures one immutable RPC/native-operation pair. Every
native currentness callback checks the complete closed HTTP profile and owned
scope, public key, N/G, record/digest and admitted ID. Real strict IDB creation
and the actual V2 host must commit and reread before any ACK. N is never inferred
from G. KWE1's capsule ID and seed header survive every V2 write. The capsule ID,
KDH1 record UUID and Core device/package UUIDs remain distinct domains.

Private wrappers correlate actual native attempt identity with the same live
RPC and dispatcher cell. A cloned object cannot substitute for a wrapper.
Commands provide no body, key, receipt, URL, transport or host. Preparing a
publication persists real HPKE state before transport. Recovery budget and the
original retry horizon are interpreted by the existing native actor, never
reset or recreated here. Failure after consumed initialization or an uncertain
native/storage operation closes the worker; a fresh factory and explicit
restore are required. No automatic signer creation or retry exists.

The unit tests cover strict protocol parsing and controlled worker startup,
channel and clock orchestration. Controlled native/store oracles are labelled
as such and do not prove crypto, real IDB, main-factory authority or Core HTTP.
Required compiled-worker acceptance before integration includes:

- Actual generated initialization precedes GET; failure and delayed startup
  never create a signer. Rebootstrap, extra endpoints/fields, wrong nonce/RPC,
  cross-port replay and malformed replies close the correct operation.
- Actual native signer plus strict IDB create and fresh-process restore return
  the same public key; header/manifest/N/G changes refuse. A missing or
  tombstoned owner never becomes an implicit create.
- Separate main/worker clock origins and slow consume callbacks refuse stale
  starts. A valid start followed by a later successful CAS still completes.
- Actual competing CAS, aborted commit, lost acknowledgement and termination
  before/after every persistence boundary never acknowledge an unverified
  successor. G-only transitions preserve the native checkpoint exactly.
- Actual private dispatcher cells accept only their captured operation and
  exact persisted bytes. Late/foreign replies cannot revive retired work.
- Restart with attempted state preserves the original request/key and spent
  recovery budget. Registration/publication and post-commit lost HTTP ACKs
  additionally require the separately isolated real Core/PG acceptance.

## Admitted-device signing commands

Status: Implemented; unit-tested against the compiled WASM device (`device-signer.worker-core.test.ts`) and the worker protocol codec. Real IndexedDB/browser acceptance stays in the hosted browser gates.

Two additional control commands, `sign-key-backup` and `sign-verification-bundle`, carry one
bounded `input` object: a backup epoch plus a sealed `KVKB1` capsule (public ciphertext,
42..262,144 bytes), or a bundle revision. They are the only commands with input; every other
command frame keeps its exact five fields. They require a restored device whose installed
KDH1 record carries an admission receipt (states `admitted`, `publication-*`, `published` or
`outcome-unknown`); the facade refuses other states before dispatch.

The worker rereads the unique device vault and requires the same host generation, device key,
KWE1 header and KDH1 frame digest as its installed tuple. It then opens a transient 9A
`BrowserConfidentialDevice` over that KWE1 checkpoint with native generation N (never G) and
the admitted device ID. Its host refuses every compare-and-swap, so signing never writes; its
`checkCurrent` requires the RPC, operation, installed tuple and accepted principal to be
unchanged. The handle is closed and freed after one signature.

`sign-key-backup` calls `signPublishKeyBackup`, which validates the capsule header against the
accepted organisation, the owner (`Me.id`) and the epoch. `sign-verification-bundle` derives
the master and self-signing seeds inside the worker with HKDF-SHA-256 over the KWE1 wrapping
seed (salt `kodera-cross-signing-seed-salt-v1`, info
`kodera-cross-signing-seeds-v1\0{organisation}\0{membership}\0{device}`), then calls
`prepareVerificationBundle`. The seeds are stable across restarts and `KVKB1` restores of the
same vault, independent of the wrapping key, zeroed after use and never cross a port.

The reply is a new `signed` control frame holding only the exact signed request body
(2..400,000 bytes) after the worker checks its fields against the input. The device status is
unchanged. The main thread sends those bytes verbatim to Core under its own bearer; a refusal
closes the worker like any accepted-command failure, so an explicit restore precedes the next
signature.

`sign-create-room` (`{channelId, algorithm: io.kodera.mls.v1}`) and
`sign-claim-key-package` (`{roomId, targetDeviceId, epoch}`) follow the same rules and reply
with the exact `create-room` or `claim-key-package` body.

## Confidential room command

Status: Implemented; the engine and page controller are tested over the compiled WASM with a
real IndexedDB store (`confidential-room.worker-core.test.ts`). Browser and live Core
acceptance stay in the hosted gates.

The `room` command carries one plain-object `input` that the worker parses again with
`parseRoomRequest` (create, join, restore, add, confirm, abort, ingest, acknowledge,
seal-attachment, send, open-attachment, close, identity, history, record-sent). The
`identity` reply carries the device ID and its canonical base64 signing key (public). Sealed
files are refused (`ineligible`): the worker injects no attachment primitive into the engine
until it reads `File` bytes itself and applies the active-file preflight. A delivered message is
written to the room's encrypted history before the reply returns it; `history` returns that
record decrypted, and `record-sent` adds this device's message once the relay accepted it. The
history key is derived in the worker from the vault seed (HKDF-SHA-256, non-extractable AES-GCM)
and never leaves it. It requires the same admitted states
as signing and holds the native operation lock with a 30-second deadline. The worker keeps one
`ConfidentialRoomEngine` per accepted context and admitted device; its compare-and-swap fence
requires the worker alive, the context accepted, the installed tuple key and the owned store
unchanged. The reply is a `room` control frame whose `result` is a `RoomReply`: room refusals
(`{kind: refused, code}`) are ordinary replies and leave the worker running; the device status
is unchanged. After a create or join the worker rereads the vault and reinstalls the tuple,
because the first room write rebinds the KDH1 record to the native device generation.

No production flag, native API, dependency, workflow or operator configuration
is changed by this slice. Generated assets currently remain a source-bound
local bootstrap; production bundle/CSP/Docker and WebView acceptance are separate.
