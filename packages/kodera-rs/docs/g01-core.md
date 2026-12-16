# G-01 confidential room core

Status: Active — G-01 core qualification passed

The native feature now enables the browser room codec and device HTTP record
module. The browser codec and all four browser adapters remain byte-for-byte
unchanged. Native helper gates in the MLS engine expose the existing checkpoint,
roster and closed relay-signing operations. Megolm pickle sealing and restore
helpers remain crate-internal and are enabled for native crypto as well as tests
and WASM browser bindings. The two adapters share synchronous
creator/Welcome preparation and device-then-room checkpoint sealing in the same
order; the extracted preparation bodies are unchanged.

`confidential_room` drives that codec synchronously. Each transition restores a
separate candidate, validates current authority and roster, constructs the
checkpoint/marks/outbox transaction, checks its complete acknowledgement, then
checks authority again before releasing output. Host and native device
generations remain independent. Clean cancellation discards the candidate;
completed-during-abort mutations quarantine the handle until authoritative
restore. The host must implement durable, atomic transactions and enforce input
caps before returning callback buffers. Defaults for unavailable roster/feed and
history services refuse operations.

The feed callback supplies a live, bounded page. The driver consumes its next
visible envelope; local epoch changes require a newly checked terminal page at
the live cursor. The history callback persists encrypted history and a pin bound
to scope, checkpoint digest/generation, cursor and receipt IDs/digests before CAS,
then verifies it after CAS. Receipt retirement requires a further verification
that durable history and visible page state both hold delivery. A host must
retain interrupted pins as replay obligations across restart. Networking and
callback execution belong off the UI thread, outside any re-entrant handle call.

`confidential_records` freezes storage and ingress caps, Web marks/history JSON
and AAD, boundary classification and staged resolution. `KRS1` follows the Web writer's
`STOP_CODES.indexOf(stop) + 1`: `1` means `re-admission-required`, `2` means
`catch-up-required`; zero is invalid. The golden tests assert both exact records.

`mobile_vault_envelope` implements the canonical length-prefixed `KMVE1` header,
HKDF info, full-header AAD and same-seed host-secret rotation. Rotation returns a
sealed candidate; the future vault owner must commit it atomically before
retiring the old OS wrap. `key_backup` provides header inspection before host
PBKDF2, distinct authentication failure and the mobile epoch cap.

## Fixtures and qualification

All fixture identities, keys and seeds are synthetic public test inputs.
`node packages/kodera-rs/vectors/generate-confidential-g01.mjs` regenerates the
WebCrypto HKDF/AES-GCM records, UTF-8 PBKDF2 inputs/results and cross-signing
continuity vectors. `tests/confidential_g01_golden.rs` checks those bytes, source
freezes, multi-member framing and transitions, malformed storage/input, exact
checkpoint generations and typed host failures. Source freezes do not substitute
for executing the WASM gate or cross-client runtime qualification.

All seven local qualification gates passed with exit code 0. Cargo dependency
resolution used `--locked --offline` throughout; formatting does not resolve
dependencies.

1. `cargo fmt --all -- --check`
2. `cargo test --locked --offline -p kodera-rs --features native-crypto`
3. `cargo clippy --locked --offline -p kodera-rs --all-targets --all-features -- -D warnings`
4. `cargo rustc --locked --offline -p kodera-rs --lib --features native-crypto -- --forbid unsafe_code`
5. `cargo check --locked --offline -p kodera-rs --no-default-features --features browser-bindings --target wasm32-unknown-unknown`
6. `cargo test --locked --offline -p kodera-rs -p kodera-rs-ffi --features kodera-rs/native-crypto`
7. `python3 scripts/ci/check-docs-truth.py`, `python3 .github/scripts/check-vendor-attribution.py .`, and `git diff --check`

The native suite passed 230 unit tests and 28 G-01 golden tests. The combined
core/bridge gate also qualifies the existing FFI integration without changing its
public surface. Durable checkpoint errors are converted exhaustively into typed
room errors, preserving capacity, storage, conflict, authority, recovery and
native cryptographic failures.

Cross-client runtime, generated Swift/Kotlin callback and OS-custody
qualification remain Planned under G-04 and FFI-ADR-0002.
