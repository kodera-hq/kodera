# ADR-0002: Production confidential FFI and vault boundary

**Status:** Accepted
**Exception owner:** Security Maintainers (Ring 0), responsible for FFI boundary, cryptographic state transitions, and dependency-upgrade review
**Deciders:** the maintainers; architectural decisions DEC-1 through DEC-5 and D-G1..D-G7 authorised by the project owner
**Amends:** [FFI-ADR-0001](0001-isolate-native-crypto-bridge.md) (Decision ABI secret-crossing clause, amended by §3 below)

## Context

Source citations in this record were checked against `main@2905eae4`
(`2905eae4631885332e1e76079d9dca441d18a6b8`). Paths are repository-relative;
line ranges describe that source revision. Accepted means the architecture is
ratified, not that the production exports or their qualification exist. All
MUST/MUST NOT clauses below are normative implementation and release gates.
The decisions DEC-1..DEC-5 are resolved; there are no open architectural questions.

The shipped bridge is still the disposable `crypto_probe` / `CryptoProbe`
(`packages/kodera-rs-ffi/src/lib.rs:25-31,59-79`). Its two-code `BridgeError`
(`CryptoFailure` / `InvalidInput`) cannot represent a production room actor's
refusals. The safe core keeps
`#![forbid(unsafe_code)]` (`packages/kodera-rs/src/lib.rs:19`); the UniFFI pin
is `=0.31.1` (`packages/kodera-rs-ffi/Cargo.toml:22-27`).

The browser already has a durable `LiveRoom` lineage: `KRI1` initial anchors,
`KDR1` v5 checkpoints and application plaintext framing in
`packages/kodera-rs/src/browser_room_state.rs:19-36`, with the actor in
`packages/kodera-rs/src/browser_room_bindings.rs:2149-2165`. Its host contract
is explicit in `packages/kodera-rs/src/browser_room_host.rs:8-28`. Page-side
commit resolution and durable delivery handoff live in
`apps/web/src/features/confidential/confidential-room-controller.ts:4-22`;
checkpoint/marks atomicity lives in
`apps/web/src/features/confidential/confidential-room.worker-core.ts:521-667`.
The public stop and parked-commit types are defined in
`apps/web/src/features/confidential/confidential-room-protocol.ts:45-46,106-110`.

The parallel native `DurableMlsRoom` lineage uses incompatible `KDR1` v2
(`packages/kodera-rs/src/mls_engine/session.rs:1941-1949`) and application
framing (`packages/kodera-rs/src/mls_engine/session.rs:521-539`).
`MlsDeviceWrite` holds **device state plus an optional initial room**, not a
room-only checkpoint (`packages/kodera-rs/src/mls_engine/device.rs:135-142`).
The `device_http_record` module is currently gated to native-crypto tests or
WASM browser bindings (`packages/kodera-rs/src/lib.rs:63-67`); it is not already
available to a production native consumer. Its generation invariants must
survive extraction, rather than being bypassed by an adapter.

Core backup sealing takes pre-hardened secret bytes, not a passphrase
(`packages/kodera-rs/src/key_backup.rs:407-420`). Legacy JSON create/restore
handlers still accept `wrapping_key_hex`
(`packages/kodera-rs/src/mobile_ffi.rs:736-812`); those handlers do not define
the production UniFFI contract. MLS admission rejects a signature key already
present in the group (`packages/kodera-rs/src/mls_engine.rs:558-563`).
The generic relay enum admits Megolm
(`packages/kodera-rs/src/mls_engine/relay_statement.rs:629-632`), while
confidential discovery refuses a non-MLS room
(`apps/server/apps/confidential/services.py:185-187`).

The app shells are not integrated: iOS targets iOS 16 and currently links only
its domain/client/auth packages (`apps/ios/project.yml:4-5,70-73`). Android
targets API 26+ (`apps/android/app/build.gradle.kts:46-49`), already minifies
Release (`apps/android/app/build.gradle.kts:69-72`), and declares neither JNA
nor LiveKit (`apps/android/app/build.gradle.kts:102-123`). Session storage has
explicit backup exclusions
(`apps/android/app/src/main/kotlin/io/kodera/android/auth/SessionStorage.kt:43-52`).
The iOS entitlement checker admits no App Group today
(`apps/ios/scripts/ci/check-app-resources.py:323-326`). These facts constrain
v1.0 vault placement and distribution; they do not prove a confidential vault
has been implemented.

## Decision

### 1. Packaging, probe retirement and D-G3

G-04 MUST delete `crypto_probe` / `CryptoProbe` and their disposable error API
when the production surface lands. Rename the generated Kotlin package to
`io.kodera.crypto`, the Swift module to `KoderaCrypto`, and its C module /
XCFramework to `KoderaCryptoFFI`; the current spike names are in
`packages/kodera-rs-ffi/uniffi.toml:1-8`. Keep UniFFI-generated conversions in
the isolated bridge and handwritten code safe. This docs-only ratification
adds no dependencies; new custody logic uses existing core primitives and OS
facilities.

Build iOS strictly as a pure staticlib, with bindgen disabled:

```bash
cargo rustc --locked -p kodera-rs-ffi --lib --no-default-features --profile mobile-ffi --target aarch64-apple-ios --crate-type staticlib
xcrun strip -S -o "$CARGO_TARGET_DIR/ios.stripped.a" \
  "$CARGO_TARGET_DIR/aarch64-apple-ios/mobile-ffi/libkodera_rs_ffi.a"
```

Package the stripped output, never the unstripped input. Build Android with
`cargo ndk -t arm64-v8a --platform 23 build --locked -p kodera-rs-ffi --lib
--no-default-features --profile mobile-ffi` and NDK `llvm-strip --strip-unneeded`;
qualify every shipped ABI as recorded in
[G-03 size provenance](../g03-size-provenance.md). The NDK library floor of 23
does not lower the application's API-26 custody floor.

Android integration MUST declare `net.java.dev.jna:jna` as an AAR with
`strictly("5.19.1")` (coordinate `net.java.dev.jna:jna:5.19.1@aar`) and retain
`isMinifyEnabled = true`. Verify the resolved runtime graph has exactly this
JNA version when both bridges integrate. Preserve JNA's selected Apache-2.0
notices. R8/ProGuard rules MUST preserve JNA's reflective/native entry points
and structure fields, and the generated bridge package; the minimum rule set
to qualify is:

```proguard
-keep class com.sun.jna.** { *; }
-keep class com.sun.jna.ptr.** { *; }
-keep class * extends com.sun.jna.Structure { *; }
-keep class io.kodera.crypto.** { *; }
```

A minified Release APK smoke test on supported physical hardware MUST load
JNA/the native library, invoke generated bindings, round-trip a room operation,
and exercise typed callback failure. A debug build cannot satisfy this gate.

The provenance record's **1,411,528-byte** stripped iOS arm64 staticlib and
multi-ABI Android measurements are **spike-only lower bounds**: probe linking
discards full MLS/room paths. They do not prove D-G3. After G-04, measure the
combined final app delta against an otherwise identical release baseline,
including JNA, shrinking, final linking and shared runtime costs. The ceiling
is **20,000,000 incremental bytes per platform**, Android per shipped ABI and
iOS after thinning. Existing CI's artifact check
(`.github/workflows/ci-native-crypto-bridge.yml:65-90`) remains a regression
check; the app delta is a separate mandatory gate.

### 2. DEC-2: authoritative mobile engine and Web parity

Select the shipped browser `LiveRoom` engine (`KRI1` / `KDR1` v5) in
`packages/kodera-rs/src/browser_room_state.rs` and
`packages/kodera-rs/src/browser_room_bindings.rs` as the **sole authoritative
v1.0 mobile engine**. Extract its state transitions into a platform-neutral
Rust module under `#![forbid(unsafe_code)]`; WASM and UniFFI become adapters
over the same implementation. Lift the necessary `device_http_record` feature
gate deliberately while preserving the safe-core boundary.

This choice is **wire-visible**, not local-only. Native `DurableMlsRoom`
frames application plaintext as `KMA1 || 0x01 || operation-id || len || body`
(`packages/kodera-rs/src/mls_engine/session.rs:521-531`) and caps signed HTTP
requests at 64 KiB (`packages/kodera-rs/src/mls_engine/session.rs:20`). Web
frames `kodera-mls-app-v1\0 || body`
(`packages/kodera-rs/src/browser_room_state.rs:33`;
`packages/kodera-rs/src/browser_room_bindings.rs:2162-2164`) and admits commit
bodies up to 786,432 bytes
(`apps/web/src/features/confidential/confidential-room-protocol.ts:15`).
Each application decoder rejects the other's framing. Therefore
`DurableMlsRoom` (`KDR1` v2) is **excluded from the v1.0 mobile FFI surface**;
it is not a fallback or a second mobile engine. `RelayAlgorithm::Megolm`
MUST NOT be exposed on that surface: the confidential discovery path accepts
MLS only. Existing Megolm-related compatibility material inside Web archives
does not authorise a mobile Megolm room API.

**G-01 prerequisite:** before refactoring `browser_room_bindings.rs`, establish
a byte-identical WASM regression gate against the current engine and capture
golden Web cross-client fixtures: `kodera-mls-app-v1\0` application framing,
`KDR1` v5, `KWE1`, the `KVKB1` inner archive, `KRI1`, `KRH1`, `KRS1`,
`RoomMarks`, `KMVE1`, and security codes. Use fixed
fixture inputs/randomness where necessary; production randomness stays fresh.
Both adapters MUST pass those fixtures in both directions. State-format,
signed-request, identity-derivation and refusal semantics must remain stable.

Port `KRH1`, `KRS1`, `RoomMarks`, controller state transitions and boundary
classification once into safe Rust, preserving
`apps/web/src/features/confidential/confidential-room.worker-core.ts:167-177,242-261,310-326`,
`apps/web/src/features/confidential/confidential-room-controller.ts:4-22`, and
`apps/web/src/features/confidential/room-boundary.ts:22-68,102-138`.
The exact terminal stop reasons are `re-admission-required` and
`catch-up-required`; `RoomParkedCommit` is exactly
`{ id, commitRequestBody, targets }`, where each target binds `deviceId` and
its public key. Preserve `RoomMarks { room, confirmed, stop, parked }`, with
marks authenticated to the checkpoint's exact generation, matching
`apps/web/src/features/confidential/confidential-room-protocol.ts:45-46,106-110`
and `apps/web/src/features/confidential/confidential-room.worker-core.ts:256-280`.
A stopped room keeps history but cannot resume MLS processing; a confidential
boundary never permits a plaintext fallback.

**Staged-commit invariant:** NEVER abort a staged commit on `unknown`, HTTP
timeout or a lost response. Leave it staged until Core returns exact
acceptance of those signed bytes/epoch, or a durable refusal naming the winning
commit at the staged epoch (including the verified passed-epoch case). Only
then confirm or abort by ID. Follow
`apps/web/src/features/confidential/confidential-room-controller.ts:9-15`;
otherwise a retry can self-fork the device. Drain live feed state through its
head before a local epoch change; restored publishable pending bytes require
fresh roster re-validation.

Restore MUST require **`inner_generation == expected_generation`**, alongside
exact epoch equality; accepting a merely newer generation is forbidden
(`packages/kodera-rs/src/browser_room_state.rs:1441-1445`).

**Pre-parse FFI input caps:** check lengths/counts before parsing or allocating
from an untrusted input or its declared lengths. Host ingress and generated
buffer/lifting qualification MUST enforce these bounds before copying payloads;
the safe Rust adapter repeats them before state transitions. Reject oversized
inputs without partial mutation. Checked arithmetic must cover aggregate
lengths, Unicode validation and hostile integer values.

| Input | Normative maximum / range | Source of parity bound |
| --- | --- | --- |
| Single wire envelope / handshake | 262,144 B | `packages/kodera-rs/src/browser_room_state.rs:30`; `apps/web/src/features/confidential/confidential-room-protocol.ts:16` |
| Commit request body | 786,432 B | `apps/web/src/features/confidential/confidential-room-protocol.ts:15` |
| Application send request body | 120,000 B | `apps/web/src/features/confidential/confidential-room-protocol.ts:14` |
| User plaintext | 65,472 B (`MAX_NATIVE_MESSAGE_BYTES - 64`), and 4,000 text characters | `packages/kodera-rs/src/browser_room_state.rs:36`; `packages/kodera-rs/src/native_scope.rs:6`; `apps/web/src/features/confidential/confidential-room-protocol.ts:19` |
| Attachments per message | 4 | `apps/web/src/features/confidential/confidential-room-protocol.ts:20` |
| Key package | 16,384 B | `packages/kodera-rs/src/browser_room_state.rs:29`; `apps/web/src/features/confidential/confidential-room-protocol.ts:17` |
| Roster | 128 members | `packages/kodera-rs/src/browser_room_state.rs:25`; `apps/web/src/features/confidential/confidential-room-protocol.ts:18` |
| `KVKB1` capsule | 42..=262,144 B | `packages/kodera-rs/src/key_backup.rs:24-27` |
| Discovery / feed page / Welcome container | 524,288 B (512 KiB) | Additional mobile ingress cap; inner wire/key-package/count bounds above still apply |

The 512 KiB outer-container cap is ratified here; it is not claimed to be an
existing Web constant. Character limits MUST match Web's string-validation
semantics across Swift/Kotlin, with golden non-ASCII cases. The capsule bound
does not shrink the separate room checkpoint limits: `KDR1` can reach 17 MiB
(`packages/kodera-rs/src/browser_room_state.rs:22`).

**Pre-parse callback storage caps:** callback-returned host storage records
crossing from disk into Rust MUST also be bounded before decode, copying or
allocation from declared lengths. Host callbacks enforce these caps before
returning records; Rust repeats the checks before decoding:

| Storage record | Normative pre-parse bound |
| --- | --- |
| `KMVE1` envelope | <= 4,096 B |
| Device checkpoint | <= 17 MiB (`MAX_SEALED_MLS_DEVICE_BYTES`) |
| `KDR1` v5 | <= 17 MiB (`MAX_KDR1_TOTAL_BYTES`) |
| `KRI1` | <= 73 B + 14 MiB (`MAX_KRI1_TOTAL_BYTES`) |
| `KRH1` | <= 12 B + 17 MiB; the enclosed `KRI1` / `KDR1` bound also applies |
| `KRS1` | Exactly 5 B |
| `RoomMarks` | Finite encoded-byte and nested count/length caps MUST be frozen in G-01 before decoder implementation; include parked commit body and roster bounds from the input table above |

All these records MUST reject oversized or inconsistent lengths before decode,
without partial mutation. Any separate callback-returned `pending_sends` or
`device_http_record` payloads, where not embedded inside the device checkpoint
or `RoomMarks`, MUST also have explicit pre-parse byte and count caps frozen
in G-01 before decoder implementation. G-01 fixtures MUST cover each bound
and its rejection.

### 3. DEC-1: narrowed Option B custody boundary

This section explicitly amends FFI-ADR-0001's Decision secret-crossing clause
(the baseline clause at lines 33–40 of `main@2905eae4`). **Option A is rejected**:
a host outer envelope would expose the identity-bearing `seed32` inside `KWE1`
on the Swift/JVM heap on every save/load, or transport up to 17 MiB of plaintext
MLS state and signature private keys across the ABI. A wrapping seed is not
an interchangeable storage-only key: cross-signing seeds derive from it
(`apps/web/src/features/confidential/device-signer.worker-core.ts:103-120`).

**Narrowed Option B is ratified with all six constraints:**

1. **Derive, never transport the identity seed.** The host generates and wraps
   ONE random non-identity 32-byte `host_secret` under OS custody. Android
   API 26+ uses a non-exportable `AndroidKeyStore` AES-256-GCM key. iOS 16+
   prefers a Secure Enclave P-256 ECIES-wrapped secret; a Keychain item is the
   fallback. The relevant Keychain custody MUST use
   `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`, without synchronisation
   or backup transfer. Transient pre-first-unlock custody unavailability fails
   closed as `HostCipherUnavailable`, retryable after unlock. Permanent OS key
   invalidation/loss while vault blobs persist returns `RestoreRequired`:
   require authoritative `KVKB1` identity transfer or new device registration.
2. **Host → Rust only, once per process unlock.** Pass `host_secret` at vault
   unlock through dedicated `HostSecret32(Zeroizing<[u8; 32]>)`, with redacted
   `Debug`, never through `Plaintext`, JSON, hex or a string. Under
   `#![deny(unsafe_code)]` with UniFFI `0.31.1`,
   `uniffi::custom_type!(..., Vec<u8>)` MUST lift infallibly into a zeroized
   transport wrapper: `try_from` MUST immediately wrap the lifted `Vec<u8>`
   in `Zeroizing::new` at entry, without rejecting length inside `try_lift`.
   Malformed input MUST never trigger a `try_lift` panic/abort or a
   `CALL_UNEXPECTED_ERROR` diagnostic string. The fallible exported Rust
   entry point MUST then validate `len == 32` into the fixed-size
   `HostSecret32(Zeroizing<[u8; 32]>)`, with redacted `Debug`, returning
   `Err(ConfidentialFfiError::InvalidInput)` on mismatch. Both success and
   rejection paths MUST zeroize Rust-owned secret buffers, with zero cloning
   or additional unzeroized Rust-side copies.
   Retain the unlocked secret only inside the Rust vault lifetime, never
   return it to the host or pass it again per room/save/load. UniFFI buffers
   and foreign-heap copies have **no physical RAM erasure guarantee**, as
   disclosed by FFI-ADR-0001; best-effort host erasure is not a stronger claim.
3. **Rust KDF and domain binding.** Rust computes
   `K_env = HKDF-SHA256(ikm = host_secret, salt = vault_salt, info = info)`
   with the existing `hkdf_sha256` primitive
   (used at `packages/kodera-rs/src/key_backup.rs:489-491`). The canonical
   `info` is exactly `"kodera-mobile-vault-env-v1\0"` followed by big-endian
   `u32`-length-prefixed canonical UTF-8/byte fields
   `(vault_id, account_id, org_id, membership_id, device_key)`, in that order,
   then big-endian `u32` `key_version`. Freeze this encoding in G-01 fixtures;
   never use ambiguous text concatenation. Enforce the identical binding on
   both platforms **in Rust**, alongside existing record AADs.
   Seal the identity-bearing `seed32` under `K_env` in one small new-magic
   **`KMVE1`** mobile vault envelope, distinct from session `KDV1` and Web
   `KWE1`. `KMVE1` MUST use the existing core `AES-256-GCM`, a fresh 12-byte
   CSPRNG nonce per seal/rotation, and a 32-byte CSPRNG `vault_salt`. Authenticate
   the full `KMVE1` header as AEAD AAD: magic, version, `vault_salt`,
   `key_version`, and the canonical
   `(vault_id, account_id, org_id, membership_id, device_key)` tuple. Freeze
   header encoding and AAD in G-01 fixtures. `seed32` NEVER crosses the ABI.
   Per-room keys MUST preserve the exact salt/scope and labels in
   `packages/kodera-rs/src/browser_room_state.rs:220-240`:
   `kodera-browser-room-kms1-key-v1\0`, `kodera-browser-room-kdr1-key-v1\0`,
   and `kodera-browser-room-megolm-pickle-v1\0`. Preserve full Web `KVKB1`
   restore interoperability inside Rust, without exposing those keys.
4. **Rotation.** Rotating the OS-wrapped `host_secret` re-seals only that single
   small `KMVE1` envelope under an incremented `key_version`, using an atomic
   durable transaction before retiring the old wrap. Room records need no
   mass rewrite. Underlying `seed32` is identity-bearing and cannot rotate
   without a device identity change; a host-key rotation MUST NOT silently
   create a new MLS or cross-signing identity.
5. **`KVKB1` backup/restore secret crossing.** Core expects a pre-hardened
   32-byte secret and performs no PBKDF2
   (`packages/kodera-rs/src/key_backup.rs:407-420`). For v1.0 the host uses
   OS-native PBKDF2-HMAC-SHA512: iOS CommonCrypto `CCKeyDerivationPBKDF`,
   Android `javax.crypto.SecretKeyFactory("PBKDF2WithHmacSHA512")`. A safe-Rust
   `KVKB1` header-inspection entry point MUST parse and validate the untrusted
   capsule's magic, bounds, principal, epoch and KDF parameters, including
   `600,000..=2,000,000` iterations in passphrase mode
   (`packages/kodera-rs/src/key_backup.rs:29-31`), BEFORE returning validated
   KDF parameters and the exact header salt to the host for OS-native PBKDF2.
   Hosts MUST NOT duplicate untrusted binary header parsing. Enforce
   Web-compatible UTF-8 passphrase encoding and output length. Android
   `PBEKeySpec(char[])` uses UTF-16 code units at its input boundary; provider
   encoding MUST be qualified with multi-byte UTF-8 and non-BMP
   (surrogate-pair) passphrase parity vectors across Web, iOS and Android API
   26+ in G-01/G-04 fixtures. Apply best-effort `PBEKeySpec.clearPassword()`
   hygiene after use. Alternatively pass the 32-byte decoded,
   checksum-validated recovery key. Only raw bytes cross
   Host → Rust through dedicated `BackupSecret32(Zeroizing<[u8; 32]>)`, with
   redacted `Debug`, never a secret string or `Plaintext`. Under
   `#![deny(unsafe_code)]` with UniFFI `0.31.1`,
   `uniffi::custom_type!(..., Vec<u8>)` MUST lift infallibly into a zeroized
   transport wrapper: `try_from` MUST immediately wrap the lifted `Vec<u8>`
   in `Zeroizing::new` at entry, without rejecting length inside `try_lift`.
   Malformed input MUST never trigger a `try_lift` panic/abort or a
   `CALL_UNEXPECTED_ERROR` diagnostic string. The fallible exported Rust
   entry point MUST then validate `len == 32` into the fixed-size
   `BackupSecret32(Zeroizing<[u8; 32]>)`, with redacted `Debug`, returning
   `Err(ConfidentialFfiError::InvalidInput)` on mismatch. Both success and
   rejection paths MUST zeroize Rust-owned secret buffers, with zero cloning
   or additional unzeroized Rust-side copies.
   No new Rust crypto dependency is
   authorised. Rust assembles/opens the identity-bearing inner archive and
   returns only the sealed capsule or a typed refusal.
6. **Retire legacy key transport.** `handle_mls_device_create` and
   `handle_mls_device_restore` accept `wrapping_key_hex` through `invoke_json`
   (`packages/kodera-rs/src/mobile_ffi.rs:736-812`). They are NOT
   UniFFI-exported and are **strictly prohibited** from any mobile FFI or host
   wiring. G-04 MUST retire these handlers, rather than re-exporting them as
   a shortcut around the narrowed custody boundary.

### 4. Host contract, atomic vault and synchronous driver

Define `HostVaultTransaction` as a **multi-record atomic durable commit** with
expected-generation checks for every touched record. A manifest names immutable
encrypted blobs and their authenticated metadata; write and durably sync blobs
before atomically replacing/durably syncing the manifest, including best-effort
`fsync` of the parent directory after manifest rename. Acknowledgement means
the complete transaction survives restart, never merely an in-memory update.
Crash recovery selects one complete manifest, never a mixture of generations.
Retain the old complete transaction until the new one is durable; recover or
garbage-collect orphan blobs without advancing cryptographic state.

Keep **two generation spaces**: `host_gen >= native_gen`, as in
`packages/kodera-rs/src/device_http_record.rs:340,378-387`. A host transaction
increments host generation exactly once; native generation either stays fixed
for host metadata changes or increments once for a cryptographic transition.
Do not force equality between these spaces. Exact inner checkpoint generation
equality in §2 remains mandatory. An optional independent rollback-detection
generation anchor may live in Keychain/Keystore; if used, recover interrupted
anchor/manifest updates explicitly and fail closed on disagreement. Without an
independent anchor, do not claim detection of rollback of all storage together.

The following table maps **every obligation** in
`packages/kodera-rs/src/browser_room_host.rs:8-28` and
`apps/web/src/features/confidential/confidential-room.worker-core.ts:521-667`
to the native host contract; controller delivery/read duties are included too.

| Obligation | Normative native contract |
| --- | --- |
| `check_current` and final release gate | Check live account/org/membership/device authority at entry, after CAS, and immediately before releasing any publishable bytes. Invalidate deterministically on sign-out, account switch, org switch, device revocation or handle close, even while a synchronous operation is running. A completed write does not authorise output after revocation. |
| `compare_and_swap_device` | Commit device checkpoint, bound HTTP record and generation/digest acknowledgement atomically. Refuse mismatched expected generations as `HostStorageConflict`. A cancellation token aborting cleanly before durable commit returns `Cancelled`, with no state mutation and no quarantine; never manufacture success. If durable commit already completed during an abort, quarantine the handle, release no output, and require authoritative restore before continuing. |
| `compare_and_swap_initial_room` | Atomically commit the device checkpoint plus generation-1 `KRI1` room anchor, fresh generation-bound `RoomMarks`, and Welcome epoch/sequence/envelope/digest binding (or creator anchor). Include every expected device/room/marks generation. A cancellation token aborting cleanly before durable commit returns `Cancelled`, with no state mutation and no quarantine. If durable commit already completed during an abort, quarantine the handle, release no output, and require authoritative restore before continuing. |
| `compare_and_swap_room` | Atomically commit `KDR1` v5, `pending_sends` and `RoomMarks`, with epoch/cursor/outbox ID-and-digest fences. A cancellation token aborting cleanly before durable commit returns `Cancelled`, with no state mutation and no quarantine. If commit already completed during abort, quarantine the actor, release no output, and require `restoreRoom` plus `pendingCommit()` fresh-roster validation before publishing. |
| Staged roster conflict and pending release | `pendingCommit()` releases nothing while a staged leaf is outside the current authorised roster. Follow Core's exact resolution rule in §2 before `abortPendingCommit(id)`. Reads during a superseded parked-commit window return `Conflict` until confirm/abort completes; they do not bypass the staged epoch. |
| Two-phase durable history handoff | Write and verify a durable history pin bound to `KRH1` / `KRS1`, scope, checkpoint generation, receipt IDs/digests and cursor BEFORE room CAS. Verify the pin and resulting checkpoint again AFTER CAS, then retire delivered receipts only when encrypted history and visible page state both hold delivery. A crash in either phase must replay the obligation, not lose a receipt. |
| Live read-order evidence | Derive the next visible envelope from live Core page state, bound to that page/head/cursor. Never accept a caller echo of the predecessor as proof of the next item or a stale terminal page as permission to change epoch. Drain through the head before a local epoch change. |
| Exclusive teardown | Invalidate authority and `close()` all active handles first, wait for in-flight work to finish/quarantine, then wipe all vault files, manifests, blobs and OS keys and verify deletion. An incomplete wipe remains a blocking failure across restart, never successful sign-out with a reusable vault. |

**Synchronous callbacks and threading:** every UniFFI operation MUST execute
strictly off the UI/main thread: a Swift actor backed by a non-main executor or
detached executor, and Kotlin IO / a single-threaded dispatcher. A Swift actor
annotation alone does not prove execution off the main thread. Serialize each
vault/room's operations and keep networking outside its handle mutex.

`HostVaultCallback` methods MUST be strictly synchronous and return `Result`;
they MUST NEVER return `Pending`. This replaces the one-poll failure mode in
`packages/kodera-rs/src/mobile_ffi.rs:674-681`. A callback MUST NEVER re-enter
any `kodera-rs-ffi` handle while the handle mutex is held, directly or through
an executor hop: that can deadlock. Authority invalidation and cancellation
tokens must remain observable without such re-entry.

The callback error type MUST implement
`From<uniffi::UnexpectedUniFFICallbackError>` and map it to
`ConfidentialFfiError::HostCallbackFailed`, discarding exception text. The
[UniFFI 0.31 callback contract](https://mozilla.github.io/uniffi-rs/0.31/foreign_traits.html#error-handling)
and [foreign-call protocol](https://mozilla.github.io/uniffi-rs/0.31/internals/foreign_calls.html#vtable-methods)
require that conversion to avoid a panic for unexpected Swift/Kotlin failures.
G-04 MUST verify it against the pinned **0.31.1** generated scaffolding with
injected unexpected failures on both platforms, including missing/malformed
callback error buffers. Do not rely on a successful normal callback as proof.

**DEC-3 companion: v1.0 vault location.** On iOS use the standard app container,
`Application Support/kodera-e2ee-vault/`, with `isExcludedFromBackup = true`.
No App Group entitlement is added for v1.0; preserve
`apps/ios/scripts/ci/check-app-resources.py:323-326`. If G-11 later enables an
NSE, its qualification includes a one-way atomic migration into an App Group
container with no simultaneously active old vault. On Android use app-private
`noBackupFilesDir/kodera-e2ee-vault/`, consistent with the no-transfer intent
of `apps/android/app/src/main/kotlin/io/kodera/android/auth/SessionStorage.kt:43-52`.

New E2EE magic (`KMVE1` / `KDR1` v5) and OS key-alias prefixes
`io.kodera.e2ee.vault.*` MUST be strictly disjoint from session vaults (`KDV1`
session and the reserved `io.kodera.session.*` namespace). This is namespace
separation, not a claim that existing aliases already use that reserved prefix:
current Android aliases include `io.kodera.app.session`,
`io.kodera.app.rust_vault` and `io.kodera.app.session_vault_v2.*`
(`apps/android/app/src/main/kotlin/io/kodera/android/auth/SessionStorage.kt:24-36`).
Never reuse those keys, session directories or the same-magic MLS device
record's decoder as a session-vault decoder.

### 5. DEC-4: admission and KVKB1 restore

v1.0 ships **admin-added device admission plus `KVKB1` restore**. Core already
requires an admin to create the room
(`apps/server/apps/e2ee/services.py:880-891`); mobile MUST retain server-enforced
admission checks. Self-signed multi-device auto-admission (D-G4) is **Deferred**
to a separate Core protocol ADR, not an implicit client-side capability.

**Restore is identity transfer, NOT multi-device cloning.** `KVKB1` carries
the device vault with identity-bearing `seed32` and the Ed25519 signing key.
Restoring a Web backup to a phone while Web stays active would clone an MLS
leaf. Restore MUST fence/retire the previous device incarnation before
activating the restored vault. If that fencing cannot be established, return
`RestoreRequired` and activate nothing. A phone used concurrently with Web
MUST register as a new device with a distinct signature key and be admitted
by an admin. MLS rejects duplicate signature keys
(`packages/kodera-rs/src/mls_engine.rs:558-563`). A successful local decrypt
alone is never evidence that identity transfer is safe.

Before host PBKDF2, restore MUST use the safe-Rust `KVKB1` header-inspection
entry point in §3.5 to validate magic, bounds, principal, epoch and KDF parameters
and return validated KDF parameters; hosts MUST NOT parse the untrusted binary
header themselves. G-01/G-04 fixtures MUST prove multi-byte UTF-8 and non-BMP
(surrogate-pair) passphrase parity across Web, iOS and Android API 26+, including
Android `PBEKeySpec(char[])` encoding and best-effort `clearPassword()` hygiene.

**Wrong-secret refusal:** `ConfidentialFfiError::InvalidBackupSecret` MUST
distinguish `KVKB1` AEAD authentication failure from structural `InvalidHeader`
so the UI can request passphrase/recovery-key re-entry. Current core opening
maps that authentication failure to `InvalidHeader`
(`packages/kodera-rs/src/key_backup.rs:542-549`); G-04 MUST preserve the failure
provenance at the decrypt boundary, rather than guessing from the existing
error. `InvalidBackupSecret` signals failure to authenticate with the supplied
secret, not proof that the capsule was untampered. Do not conflate it with
general MLS `AuthenticationFailed`.

**Epoch parity:** mobile `KVKB1` sealing MUST enforce
`backup_epoch <= 0xffff_ffff`, the narrower Web-compatible cap, although core
admits `2^53 - 1` (`packages/kodera-rs/src/key_backup.rs:33`). Golden fixtures
MUST cover both the cap and cap-plus-one, native PBKDF2 and recovery-key modes,
cross-signing/security-code continuity, wrong secrets and fenced transfer.

### 6. Closed errors, fail-stop policy and runtime qualification

Production exports MUST return a string-free, fieldless
`ConfidentialFfiError` with
`#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Error)]`. It MUST NOT use
`#[uniffi(flat_error)]`: a non-flat fieldless `uniffi::Error` lowers only the
discriminant, whereas `flat_error` serializes `Display` strings over the ABI.
The closed union of the four mapping tables below comprises exactly the 34
distinct target variants listed there. Do not return diagnostic strings, raw
upstream errors or exception messages. Implement exhaustive
matches so an added source variant requires an explicit boundary decision.

All 13 `RoomFailure` variants
(`packages/kodera-rs/src/browser_room_state.rs:40-54`) map as follows:

| `RoomFailure` | `ConfidentialFfiError` |
| --- | --- |
| `InvalidInput` | `InvalidInput` |
| `Busy` | `Busy` |
| `Closed` | `Closed` |
| `RestoreRequired` | `RestoreRequired` |
| `Context` | `Context` |
| `Storage` | `Storage` |
| `Conflict` | `Conflict` |
| `Crypto` | `Crypto` |
| `Capacity` | `Capacity` |
| `Replay` | `Replay` |
| `EpochMismatch` | `EpochMismatch` |
| `UnauthorisedDevice` | `UnauthorisedDevice` |
| `ScopeMismatch` | `ScopeMismatch` |

All 11 `KeyBackupError` variants
(`packages/kodera-rs/src/key_backup.rs:61-73`), plus the required distinct
authentication refusal, map as follows:

| Backup source / condition | `ConfidentialFfiError` |
| --- | --- |
| `CapsuleBounds` | `CapsuleBounds` |
| `InvalidMagic` | `InvalidMagic` |
| Structural `InvalidHeader` | `InvalidHeader` |
| `InvalidPrincipal` | `InvalidPrincipal` |
| `InvalidEpoch` | `InvalidEpoch` |
| `InvalidKdfParameters` | `InvalidKdfParameters` |
| `InvalidEncoding` | `InvalidEncoding` |
| `CiphertextTooShort` | `CiphertextTooShort` |
| `OrganisationMismatch` | `OrganisationMismatch` |
| `AccountMismatch` | `AccountMismatch` |
| `EpochMismatch` | `BackupEpochMismatch` |
| `KVKB1` open AEAD authentication failure (currently collapsed at `packages/kodera-rs/src/key_backup.rs:549`) | `InvalidBackupSecret` |

All eight `NativeCryptoError` variants
(`packages/kodera-rs/src/native_scope.rs:10-19`) map as follows at the native
boundary; preserve typed provenance before the current room-layer conversion
can collapse authentication failure into `Crypto`
(`packages/kodera-rs/src/browser_room_state.rs:76-88`).

| `NativeCryptoError` | `ConfidentialFfiError` |
| --- | --- |
| `InvalidInput` | `InvalidInput` |
| `ScopeMismatch` | `ScopeMismatch` |
| `EpochMismatch` | `EpochMismatch` |
| `UnauthorisedDevice` | `UnauthorisedDevice` |
| `AuthenticationFailed` | `AuthenticationFailed` |
| `Replay` | `Replay` |
| `Capacity` | `Capacity` |
| `Storage` | `Storage` |

| Host / lifecycle source or condition | `ConfidentialFfiError` |
| --- | --- |
| Transient OS custody unavailability, including pre-first-unlock (retryable after unlock) | `HostCipherUnavailable` |
| Permanent OS key invalidation/loss while vault blobs persist (authoritative `KVKB1` transfer or new device registration required) | `RestoreRequired` |
| Expected-generation CAS conflict | `HostStorageConflict` |
| Durable storage read/write/sync or deletion unavailable | `HostStorageUnavailable` |
| Unexpected callback failure, including `UnexpectedUniFFICallbackError` | `HostCallbackFailed` |
| Pre-parse size/count limit or checked-arithmetic exhaustion | `Capacity` |
| Clean cooperative pre-commit cancellation (no durable mutation occurred) | `Cancelled` |
| Quarantined handle (completed-during-abort mutation) | `Quarantined` |
| Authoritative restore/identity-transfer prerequisite missing | `RestoreRequired` |
| Call after explicit handle close | `Closed` |
| Persistent `re-admission-required` stop | `ReAdmissionRequired` |
| Persistent `catch-up-required` stop | `CatchUpRequired` |

`Replay` is a cryptographic replay refusal, **never a store conflict**;
`Storage` is the core storage refusal, **never a quarantined handle**. The
typed `Quarantined`, `HostStorageConflict`, `HostStorageUnavailable` and
`HostCallbackFailed` codes retain their distinct recovery actions. Invalid
UTF-8 or malformed scalar/format input maps to `InvalidInput` unless a specific
backup structural code above applies. Host authority loss uses `Context` or
`UnauthorisedDevice` according to the failed authority check, with no output.

**Honest fail-stop policy:** retain `panic = "abort"` in `profile.mobile-ffi`
(`Cargo.toml:23-29`); an unwind catcher cannot recover that artifact. Audit the
following existing sites before exposing their paths:

| Existing site | Scope and required treatment |
| --- | --- |
| `packages/kodera-rs/src/key_backup.rs:560-565` and `packages/kodera-rs/src/mls_engine/relay_statement.rs:34-47` | `getrandom::fill(...).expect("os csprng")` in **test-only helpers**, not production abort sites. Do not misclassify their reachability. |
| `packages/kodera-rs/src/browser_bindings.rs:8-10` | Documents that upstream `OpenMlsRustCrypto` provider construction can panic on entropy failure; production native paths MUST scope this unrecoverable OS CSPRNG failure as fail-stop. |
| `packages/kodera-rs/src/mls_engine.rs:190,332,336,452` | Ed25519 ciphersuite key-size and staged-provider `expect` invariants. Prove hostile inputs cannot violate them; remove/refuse any input-reachable violation before export. |
| `packages/kodera-rs/src/mls_engine/persistence.rs:87,91` | Provisional-provider presence invariants on restore/accept. |
| `packages/kodera-rs/src/mls_engine/device.rs:263,865,868` | Ciphersuite key-size and staged-session presence invariants. |

**Production gate carried from FFI-ADR-0001:** static audit plus fuzzing MUST
demonstrate **zero panics on any untrusted input**, malformed wire/storage
bytes, invalid UTF-8, `u64::MAX`, clock rollback or host callback failure.
Audit reachable dependencies, generated lifting/lowering, length arithmetic,
state transitions and callback conversion, not just handwritten wrappers.
Internal invariants are not an exemption for attacker-triggerable aborts.
Unrecoverable OS CSPRNG failure is explicitly **fail-stop (`abort`)**, with
crash-consistent authoritative restore on next launch. Never retry a possibly
mutated live handle. Panic/expect strings MUST NEVER contain secret material.

Runtime security qualification MUST exercise real generated Swift and Kotlin
entry points on supported devices: malformed/boundary-sized inputs and every
error-table row; unexpected callback failures; cancellation before/during/after
durable commit; revocation between CAS and output; concurrent generation
conflicts; interrupted history handoff/manifest/key rotation; process death
and restart; first-unlock refusal; complete teardown and failed deletion;
Web/mobile golden fixtures, transfer fencing and minified Release execution.
Record reproducible evidence before production exports integrate. Static
security review of this architecture is complete; runtime qualification is
**Planned and mandatory**, not waived by ratification.

Use zero logging crates (`log` / `tracing`) and zero stdout/stderr writes on
non-test boundary paths, including callbacks and errors. All secret types MUST
have redacted `Debug`. `Zeroizing` claims cover Rust-owned protected buffers
and their defined lifetimes only, not compiler spills, upstream allocations,
ABI serialization copies or physical erasure of Swift/JVM heaps. Test-only
public fixture output does not authorise production output.

### 7. DEC-3: generic notifications and G-11

Generic localized notifications (**"New confidential message"**) are the
authoritative v1.0 baseline (D-G6). Push payloads and rendering MUST expose no
message plaintext or key material. No background path may touch MLS/Megolm
ratchet state until G-11 is qualified. v1.0 notification delivery does not
require unlocking or opening the confidential vault.

#### Non-Normative Future Hypotheses (G-11)

The proposed **2 MiB** state cap and **16 MiB** Instruments `phys_footprint`
target are hypotheses, not accepted NSE budgets, release criteria or claims
about present hardware. A staged receive clones the provider store
(`packages/kodera-rs/src/mls_engine.rs:504-509`); persistence adds transient
serialization/sealing/restoration buffers
(`packages/kodera-rs/src/mls_engine/persistence.rs:115-157,280-305,333-354`).
Budget exploration must account for roughly four transient copies and an
estimated **5–7x state-size** footprint, plus provider/runtime overhead. These
are working estimates, not measured bounds. G-11 MUST measure peak memory and
execution time empirically on physical hardware before adopting an NSE budget,
and qualify process concurrency, custody availability and the one-way App
Group migration in §4. It does not relax the v1.0 generic-notification baseline.

### 8. DEC-5: distribution, MPL-2.0 and REL-10

Initiate US EAR Category 5 Part 2 and French ANSSI filings immediately in
parallel with G-01 / G-04; counsel owns final classification, applicable filing
routes and clearance evidence. This ratification directs that work and does
not claim a filing or clearance has already occurred.

**Binary-content release gate:** before any mobile bridge integration can
produce a release artifact, add a CI check that verifies release app
configurations **do not link `KoderaCryptoFFI` / `libkodera_rs_ffi.so`** until
all of the following hold: REL-10 is closed with counsel's evidence; MPL-2.0
source availability is published; and export declarations/checks are updated
together. Inspect the resolved link inputs and final app artifacts (iOS link
map/symbols and embedded frameworks; Android APK/AAB native entries), including
statically linked code, rather than trusting a runtime feature flag or the
absence of a dylib filename. A false runtime flag cannot make linked crypto
absent from a distributed binary. This CI check is **Planned**; this docs-only
ratification changes no workflow or application code.

Preserve FFI-ADR-0001's MPL-2.0 obligations for the eight `0.31.1` crates:
`uniffi`, `uniffi_bindgen`, `uniffi_core`, `uniffi_internal_macros`,
`uniffi_macros`, `uniffi_meta`, `uniffi_pipeline`, `uniffi_udl`, plus generated
covered Swift/Kotlin/scaffolding files. Publish exact source, generation inputs,
configuration, commands and notices at a durable public release source URL;
verify app notices and the downloadable source bundle before shipping. This
is the existing named-package exception, not permission for new dependencies.

Update `ITSAppUsesNonExemptEncryption` in `apps/ios/App/Info.plist` according
to counsel's classification, together with the currently-false-only check at
`apps/ios/scripts/ci/check-app-resources.py:627-630` and its negative fixture at
`apps/ios/scripts/ci/check-app-resources.selftest.sh:1280-1282`. These are the
verified locations at this revision; no obsolete line range is normative.
Keep releases without the bridge gated to their existing declarations until
that coordinated change is qualified. Distribution remains blocked until all
release conditions are evidenced; architectural acceptance is not clearance.

## Options considered

| Option | Resolution |
| --- | --- |
| DEC-1 Option A: host outer envelope / identity-bearing plaintext crossing | Rejected: exposes identity seed repeatedly or transports large plaintext state/private keys. Narrowed Option B in §3 is accepted. |
| DEC-2 native `DurableMlsRoom` v2 or two mobile engines | Rejected: incompatible wire framing, request bounds and checkpoint lineage. Extract the browser lineage once. |
| DEC-3 v1.0 background ratchet / NSE with assumed memory budget | Rejected for v1.0: generic notifications and standard app-private vaults are accepted. G-11 hypotheses require physical-device qualification. |
| DEC-4 cloned restore or client-only auto-admission | Rejected: restore transfers identity; simultaneous devices require distinct keys and admin admission. D-G4 needs a separate Core ADR. |
| DEC-5 runtime-only release flag | Rejected: linked binary content controls release qualification. Parallel filings and the REL-10 binary gate are accepted. |

## Consequences

FFI-ADR-0001 is accepted with an explicit, narrow production secret-crossing
amendment. Independent boundary security review is complete. G-01 fixtures
and the WASM regression gate precede extraction; G-04 owns the production
surface, protected secret lifting, callback conversion, error provenance and
legacy-handler retirement. Final D-G3 requires post-G-04 combined app
measurement. §6 carries the panic and runtime security qualification gates
without an impossible universal no-panic claim.

All five architectural decisions are ratified. Implementation and distribution
remain Planned under the normative gates above; D-G4 auto-admission and G-11
background ratchet work are Deferred. Release maintainers enforce REL-10,
MPL-2.0 publication and coordinated export declarations before any linked
mobile crypto app ships. A failed gate blocks that implementation or release;
it does not reopen a resolved architectural choice.
