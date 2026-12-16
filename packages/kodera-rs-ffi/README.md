# Confidential native crypto boundary

Status: Production FFI surface implemented; application integration and device runtime qualification remain Planned.

`KoderaCrypto` (Swift, C module `KoderaCryptoFFI`) and `io.kodera.crypto`
(Kotlin) expose the synchronous MLS device vault, shared `LiveRoom` actor,
boundary classifier and policy functions specified by
[FFI-ADR-0002](docs/adr/0002-production-confidential-ffi-and-vault-boundary.md).
The disposable probe has been retired. The core retains `#![forbid(unsafe_code)]`;
this isolated crate uses `#![deny(unsafe_code)]`, with only UniFFI 0.31.1 procedural
macro scaffolding supplying ABI conversions. No dependency was added.

## Custody and calling contract

The host supplies a non-identity 32-byte OS-custodied secret through
`HostSecretInput`, or a pre-hardened recovery/PBKDF2 secret through
`BackupSecretInput`. These input-only types lift infallibly, immediately guard
Rust-owned buffers, and validate length in fallible entry points. Errors are 34
closed, fieldless discriminants; callback exception text is discarded.
`MessageBytes` protects user message buffers until ABI serialization. Debug
implementations redact vaults, keys and message data. Rust-owned buffers are
zeroized on drop; foreign serialization copies and physical heap erasure are
outside that guarantee.

`createVault` and `restoreMobileBackup` are generated top-level factory functions
returning a record containing the device handle and sealed records. Rust also
provides `ConfidentialDevice::create_vault` and `::restore_mobile_backup`.
UniFFI constructors can return only their object handle, so `unlockVault` is a
named object constructor. The identity seed is generated inside Rust from the
mobile OS CSPRNG, held only in protected Rust memory, and never exported.
`KMVE1` rotation preserves it and increments the envelope key version. Hosts
must atomically persist the new envelope before retiring the old OS wrap.

Register a fresh device with Core before calling `admitDevice`; its supplied
admitted ID must come from an authoritative response for this signing key.
Persist returned device checkpoints and matching HTTP records atomically before
publishing a package or using the next generation. `attachDeviceRecord` accepts
an already durable, generation/digest-bound `KDH1` record for backup. Host and
native generations are separate; host generation can exceed native generation.
Room creation/join take a bounded snapshot of that durable transaction, and
commit their updated device and room records through the host's initial CAS.
Device handles are serialized with a mutex and linked to their room actors;
closing a device invalidates and closes its rooms. Close is idempotent and
poisoned mutexes fail closed.

All operations belong on an executor off the UI/main thread. `HostVaultCallback`
is strictly synchronous: return cached live network evidence, perform durable
local transactions, and never re-enter any handle from a callback. Re-entrant
operations return `Busy`; callbacks must not call `close`. Authority invalidation
must be visible independently of the executor. Networking occurs outside handle
mutexes. Successful CAS acknowledges the exact generations and record digests
only after the whole transaction is durable. Interrupted/partial host storage
cannot be acknowledged as success.

Feed pages carry an optional `stagedCommit` resolution bound to both the pending
ID and SHA-256 of the exact signed request. The callback supplies fresh durable
Core evidence with the cached page, including when requested solely to resolve
a staged operation. Missing/mismatched evidence is `Unknown`: confirmation and
abort refuse it. A timeout never authorizes abort. The actor supports application/commit reads in Core feed order, replayable deliveries, two-phase history handoff and
terminal `KRS1` stops. Stops require an empty outbox, no staged commit and no
outstanding delivery obligations. After restore, replay and acknowledge receipt
obligations before stopping; an opaque restored receipt set fails closed until
a new verified history handoff proves it empty. History remains readable after
stop. The sole room lineage is `KRI1` / `KDR1` v5 with
`kodera-mls-app-v1\0` framing.

Backup sealing builds the Web-compatible vault archive and its inner `KWE1`
inside Rust. After generation one, attach the current `KDH1` record first.
`inspectKvkb1Header` validates the capsule before the host invokes OS PBKDF2.
Passphrase mode receives the exact 16-byte PBKDF2 salt; recovery mode can request
fresh salt. Mobile sealing admits epochs through `u32::MAX`. Restore requires
an explicit authoritative fence of the previous incarnation and preserves exact
device generation, seed and cross-signing identity. Wrong-secret authentication
is `InvalidBackupSecret`; structural errors retain their own discriminants.
The restore result includes the optional `deviceHttpRecord` and `hostGeneration`;
persist them atomically with the restored device checkpoint before restarting.

The Rust adapter repeats the ADR's size/count caps before decoding or forwarding:
4,096-byte vault envelopes, 17 MiB device checkpoints, 262,144-byte wire envelopes,
16,384-byte key packages, 128-member rosters, 524,288-byte feed containers, bounded
room records/history/outboxes, and 42..=262,144-byte backup capsules. Hosts must
also cap foreign input and callback buffers **before** allocation/copying;
standard generated UniFFI byte-array lifting itself is not a preallocation cap.
The shared message decoder enforces 4,000 UTF-16 code units and four attachments.
Security-code derivation matches the Web transcript and 8×4 decimal/vocabulary
output; only 32-byte MLS signing keys are admitted by this API.

## Reproduce bindings and local qualification

Use Rust 1.94 or later with the workspace lockfile and cached crates. Do not
commit generated bindings or binaries. Generate into a disposable directory:

```bash
cargo test --locked --offline -p kodera-rs -p kodera-rs-ffi --features kodera-rs/native-crypto
cargo clippy --locked --offline -p kodera-rs -p kodera-rs-ffi --all-targets --all-features -- -D warnings
cargo rustc --locked --offline -p kodera-rs --lib --features native-crypto -- --forbid unsafe_code
cargo build --locked --offline -p kodera-rs-ffi --lib
cargo run --locked --offline -p kodera-rs-ffi --features bindgen --bin kodera-ffi-bindgen -- \
  generate --library target/debug/libkodera_rs_ffi.dylib \
  --language swift --language kotlin --config packages/kodera-rs-ffi/uniffi.toml \
  --out-dir /tmp/g04-bindgen-check --no-format
```

Expected outputs are `KoderaCrypto.swift`, `KoderaCryptoFFI.h`,
`KoderaCryptoFFI.modulemap`, and `io/kodera/crypto/kodera_crypto.kt`.
Remove the temporary output after inspection. Tests exercise generated Rust
C-ABI entry points and callback vtables, including malformed/missing callback
error buffers, typed errors, invalid secret lengths, vault backup/restore and
an Alice–Bob room lifecycle. These host-side checks do not qualify Swift/JVM
runtime memory ownership or physical mobile devices.

For shipped iOS builds use a pure staticlib with bindgen disabled:

```bash
cargo rustc --locked --offline -p kodera-rs-ffi --lib --no-default-features \
  --profile mobile-ffi --target aarch64-apple-ios --crate-type staticlib
```

Package the separately stripped output (`xcrun strip -S`), never the unstripped
archive. Android uses `cargo ndk -t arm64-v8a --platform 23 build --locked --offline
-p kodera-rs-ffi --lib --no-default-features --profile mobile-ffi`, followed by
NDK `llvm-strip --strip-unneeded`. The application custody floor remains API 26.
The host bindgen feature must remain disabled in distributed libraries.

## Mandatory integration and release gates

Device runtime qualification remains **Planned**: real generated Swift/Kotlin
entry points, unexpected exceptions and malformed callback buffers, OS PBKDF2
UTF-8/non-BMP parity, cancellation around durable commit, revocation before
release, concurrency, crash recovery, first unlock, key rotation and complete
teardown. OS CSPRNG failure remains fail-stop. Zero-panic fuzz/audit qualification
of reachable dependencies and generated lifting remains mandatory.

D-G3 remains **Planned**. [G-03 measurements](docs/g03-size-provenance.md) are
spike-only lower bounds. Measure final release app deltas, including final
linking, JNA and shrinking: at most 20,000,000 incremental bytes per platform,
Android per shipped ABI and iOS after thinning. Android must resolve exactly
`net.java.dev.jna:jna:5.19.1@aar`, preserve its selected Apache-2.0 notices, retain
JNA and `io.kodera.crypto` reflective entry points, and pass a minified Release
physical-device callback/room smoke test.

REL-10, counsel's export-clearance evidence, MPL-2.0 source availability and the
binary-content CI release gate remain **Planned**. Applications must not ship
linked bridge code until those gates close. This change adds no application
integration, distribution clearance, notification background processing or
self-signed multi-device admission. See the ratified ADR for the complete gates.
