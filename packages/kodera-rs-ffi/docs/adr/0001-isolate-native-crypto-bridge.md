# ADR-0001: Isolate generated native crypto bindings from the safe Rust core

**Status:** Accepted (amended by [FFI-ADR-0002](0002-production-confidential-ffi-and-vault-boundary.md) for the production host-secret and backup-secret crossing)
**Exception owner:** Security Maintainers (Ring 0), responsible for export and dependency-upgrade review
**Deciders:** the maintainers; bridge, boundary and size ceiling authorised by the project owner

## Context

The native clients need the same cryptographic engines as the browser.
`kodera-rs` provides them behind `native-crypto` and retains
`#![forbid(unsafe_code)]`. Its empty `uniffi-bindings` feature supplies no ABI.
The project owner's D-G1, D-G2 and D-G3 decisions select UniFFI with pinned
Android JNA, a separate bridge crate, and an incremental ceiling of 20,000,000
bytes per platform (Android per ABI, iOS after thinning). The concrete spike
boundary and its evidence are accepted; production qualification gates are
carried forward normatively into FFI-ADR-0002, Decision §6.

## Decision

Keep all first-party native FFI exports and generated unsafe conversions in
`packages/kodera-rs-ffi`. Depend on the safe core with `native-crypto`; do not
weaken its lint, move cryptography into adapters or enable its empty binding
feature. Pin UniFFI to `=0.31.1` (MPL-2.0). Generate Swift and Kotlin together
using that version. Swift uses the C ABI directly; Kotlin uses exactly
`net.java.dev.jna:jna:5.19.1@aar`, with a strict version constraint when integrated
(anticipating alignment with `io.livekit:livekit-android:2.31.0` /
`livekit-ffi-android:0.13.2` when both native bridges integrate).
Neither LiveKit nor JNA is currently declared in
`apps/android/app/build.gradle.kts:102-123` at `main@2905eae4`.
JNA offers Apache-2.0 OR LGPL-2.1-or-later; select Apache-2.0 and preserve notices
([upstream licence](https://github.com/java-native-access/jna/blob/5.19.1/LICENSE)).

The spike exports only an ephemeral probe: create software MLS credentials,
encrypt/decrypt one Megolm message with a synthetic scope, return public data and
the caller's plaintext. Delete this probe when the room API arrives; do not extend it.
For the spike, long-lived secrets (private keys, seeds, session keys, pickle keys
and recovery keys) never cross the ABI as arguments, record fields or return
values; future state stays behind opaque Rust-owned objects. Plaintext is the
only sensitive data allowed across the spike ABI. For production, Decision §3
of FFI-ADR-0002 explicitly amends this clause: only dedicated host-secret and
backup-secret types may additionally cross Host → Rust, under its custody rules;
identity seeds and private keys remain Rust-owned. Input and returned plaintext
live in `Zeroizing` on the Rust side until UniFFI lowering; its serialization
copy, ABI buffers and foreign heaps
have no guaranteed erasure. The core re-exports its existing `Zeroizing` type so
the bridge adds no dependency. No persistent object is exported. This is not the
future room API, authenticated key delivery or secure storage.

Review every new export and UniFFI upgrade for ABI ownership, lengths, error
mapping, panic behaviour, secret lifetime and generated output changes. No
handwritten `unsafe`, `#[no_mangle]` or `extern "C"` is admitted. A change to this
boundary requires a separate ADR and dedicated Security Maintainer review.
Never copy generated exports into the core.
Upstream dependencies can contain unsafe code; this exception scopes first-party
source and does not claim that the entire dependency graph is unsafe-free.

Both bridge crate roots carry `#![deny(unsafe_code)]`: the compiler refuses
handwritten unsafe blocks and unmangled exports while accepting UniFFI's external macro expansion. The `core_keeps_unsafe_forbidden`
test guards the core's crate-level lint, and the scaffolding tests exercise actual generated entry points and owned buffers.
The active `native-crypto-bridge` job in
`.github/workflows/ci-native-crypto-bridge.yml:54-90` runs G-02 tests and safety
checks, mobile artifact builds, stripping and a 20,000,000-byte D-G3 artifact
ceiling check. Its commands (CI selects Rust `+1.94.0`) are:

```bash
cargo test --locked -p kodera-rs -p kodera-rs-ffi --features kodera-rs/native-crypto
cargo clippy --locked -p kodera-rs -p kodera-rs-ffi --all-targets --all-features -- -D warnings
cargo rustc --locked -p kodera-rs --lib --features native-crypto -- --forbid unsafe_code
```

The build/strip commands and their measurement limits are recorded in
[G-03 size provenance](../g03-size-provenance.md). The artifact ceiling is a
regression check, not proof of the final incremental app budget.

## MPL-2.0 review

Status: Reviewed for the unmodified pinned 0.31.1 packages and generated bridge;
mobile distribution obligations below are required before shipping.

This review admits exactly `uniffi`, `uniffi_bindgen`, `uniffi_core`,
`uniffi_internal_macros`, `uniffi_macros`, `uniffi_meta`, `uniffi_pipeline` and
`uniffi_udl` at 0.31.1, with registry checksums in `Cargo.lock`. No upstream file
is modified. Runtime scaffolding and the host-only generator are both covered
by the [upstream licence](https://github.com/mozilla/uniffi-rs/blob/v0.31.1/LICENSE).
The release SBOM's named-crate review list admits these eight packages; it does
not allow MPL-2.0 generally. Upgrades require renewed review.

[MPL-2.0 §§3.1–3.4](https://www.mozilla.org/en-US/MPL/2.0/) require retention of
covered-file notices and source availability when executable forms ship. Separate
application files may retain their existing licence as a larger work. Treat
Rust scaffolding and Swift/Kotlin bindings containing template-derived code as
covered output; generation does not remove these duties.

Before either iOS or Android distribution, release maintainers must bundle
MPL-2.0 and upstream copyright notices in each app's third-party notices, with
a clear source-availability link. Publish the exact unmodified eight crate
sources plus generated covered files, generation inputs/configuration and pinned
command/version alongside that app release, under MPL-2.0, at a durable public
release source URL. Notices must identify that URL and how to obtain the source
without charge. Keep any later covered-file changes and their notices there too.
Verify both app notices and the downloadable source bundle before release; an
upstream tag alone does not supply the app's generated files. No binary or app
is distributed by this spike; notice wiring and publication remain integration
gates, not implemented app features.

The host-only `basic-toml` 0.1.10 parser comes through
`uniffi_bindgen -> askama -> askama_derive`. Its unmaintained advisory
RUSTSEC-2026-0374 is bound by package, version and classification in
`security/cargo-advisory-allowlist.json`; it is excluded from mobile libraries
with bindgen disabled. Remove that exception when upstream replaces the parser.

## Options considered

| Option | Assessment |
| --- | --- |
| UniFFI + pinned JNA | Selected by D-G1. One generated Swift/Kotlin schema and buffer/error protocol; adds Android JNA and generated unsafe code to audit. |
| C ABI + manual JNI | Avoids JNA, but requires handwritten ownership, JNI references, exception mapping and two binding layers. More unsafe code and maintenance; rejected by D-G1. |
| Put UniFFI in the core | Violates D-G2 and the core's zero-unsafe contract; rejected. |
| Separate Swift/Kotlin crypto | Duplicates protocol logic and breaks the shared-engine objective; rejected. |

## Size evidence

Status: Initial historical baseline measured on 2026-12-10, superseded for
packaging and the JNA pin by the 2026-12-14 addendum and
[G-03 size provenance](../g03-size-provenance.md); spike artifacts only.

The workspace's `mobile-ffi` profile inherits release and requests `lto = true`,
`opt-level = "z"`, `strip = "symbols"`, `panic = "abort"`, `codegen-units = 1`.
The host bindgen feature is disabled for platform builds. Only the installed
`aarch64-apple-ios` and `aarch64-linux-android` device targets are measured.
Android uses cargo-ndk 4.1.2 and NDK 27.1.12297006. Rust is 1.94.1.

| Artifact | Raw bytes | Comparison with 20,000,000 bytes |
| --- | ---: | --- |
| iOS device arm64 static archive, before extra strip | 47,620,384 | Build archive, not the thinned/stripped measure |
| iOS device arm64 static archive, after `xcrun strip -S` | 11,896,608 | Artifact below cap; not an app-size budget |
| Android arm64-v8a stripped `.so` | 1,038,144 | Below cap, excluding JNA |
| JNA 5.18.1 entire downloaded AAR (ZIP, all bundled ABIs) | 522,677 | Historical pin only; superseded by 5.19.1 below |
| JNA 5.18.1 arm64-v8a `libjnidispatch.so`, uncompressed | 176,520 | Historical native share; unchanged in 5.19.1 |
| JNA 5.18.1 `classes.jar`, uncompressed from AAR | 220,845 | Historical, before DEX conversion/shrinking |
| Android arm64 bridge + JNA 5.18.1 native + classes.jar | 1,435,509 | Historical artifact proxy; excludes packaging and LiveKit |
| Android armeabi-v7a / x86_64 bridge | Unmeasured in initial baseline | Measured on 2026-12-14; see provenance |

The iOS archive already contains only arm64 (`xcrun lipo -archs`); no universal
archive or simulator contribution is counted. `strip -S` is required in addition
to the Cargo profile because bundled standard-library objects contain debug
data. `nm` confirms the generated probe and checksum exports survive stripping.
Android's ELF header confirms AArch64 and its dynamic symbol table retains the
same exports. No XCFramework or installed app was built in that initial run.

Reproduce the current builds using [G-03 size provenance](../g03-size-provenance.md),
then measure with `stat -f '%z'`. Retrieve the approved pinned AAR from
[Maven Central](https://repo.maven.apache.org/maven2/net/java/dev/jna/jna/5.19.1/jna-5.19.1.aar)
and read ZIP entry `file_size` for the JNA native/class values. The following
SHA-256 values belong only to the initial 2026-12-10 baseline (JNA 5.18.1):

```text
iOS stripped archive: 6167812be58a82a6757ece03e6b7b3ebedc17b8a409e2bff69eb116ff2f5c617
Android arm64 .so:    0b2dc5e394d846824117097b9ae9e8ed8d413feb61645383a5bac8b7b8c9ef37
JNA AAR:             7f053e3ec99e14dd71259c82c1c8a02738d64a13c31226b2acc170f3060951e0
```

LiveKit's share is not measured here. Static archive bytes are not an installed
app delta: final linking, dead stripping, platform frameworks, JNA classes and
packaging change the result. LTO execution was not independently established
for the mixed rlib/staticlib/cdylib build. Linking a minimal probe can discard core paths that the full room
API will retain. These initial measurements are historical; the 2026-12-14
pure `--crate-type staticlib` LTO run measured the stripped iOS arm64 archive at
**1,411,528 bytes (1.35 MiB)**, with simulator/XCFramework and multi-ABI Android
packaging recorded in [G-03 size provenance](../g03-size-provenance.md).
Both runs are spike-only lower bounds. Final D-G3 must be re-measured after
G-04 replaces `crypto_probe`, with final combined app integration, against the
20,000,000-byte incremental budget per platform; neither run proves it.

### Addendum (2026-12-14 — JNA 5.19.1 pin alignment)

Authorised by the project owner on 2026-12-14: the approved Android JNA coordinate moved from
`5.18.1@aar` to `5.19.1@aar` to match the transitive dependency pulled by
`io.livekit:livekit-android:2.31.0` (`livekit-ffi-android:0.13.2` ->
`net.java.dev.jna:jna:5.19.1`) and avoid a Gradle version conflict when both bridges
are integrated. Licence terms remain Apache-2.0 OR LGPL-2.1-or-later (Apache-2.0
selected).

Verified Maven Central artifact
([`jna-5.19.1.aar`](https://repo.maven.apache.org/maven2/net/java/dev/jna/jna/5.19.1/jna-5.19.1.aar)):

| Artifact | Raw bytes | Notes |
| --- | ---: | --- |
| JNA 5.19.1 entire downloaded AAR (ZIP, all bundled ABIs) | 525,093 | +2,416 bytes vs 5.18.1 |
| JNA 5.19.1 `classes.jar`, uncompressed from AAR | 223,133 | Compressed 205,779 bytes |
| JNA 5.19.1 `arm64-v8a` `libjnidispatch.so`, uncompressed | 176,520 | Unchanged vs 5.18.1 (compressed 43,204 bytes) |
| JNA 5.19.1 `armeabi-v7a` `libjnidispatch.so`, uncompressed | 126,496 | Compressed 45,283 bytes |
| JNA 5.19.1 `x86_64` `libjnidispatch.so`, uncompressed | 126,912 | Compressed 45,050 bytes |

```text
JNA 5.19.1 AAR SHA-256: b57125cb7d16253f0d65a80f7d3a4c3664effa711b8bdbb7f87fb572ce1624ed
```

## Consequences

The core's safety boundary is preserved and native bridge generation becomes
reproducible without installing a bindgen command globally. Bindgen's optional
transitive dependencies stay out of mobile builds. Generated bindings and
artifacts are disposable external scratch output, never versioned.

Independent security review of the boundary and its corrections is complete;
this ratification closes that acceptance condition. Simulator slices and a
two-slice XCFramework were measured in the 2026-12-14 spike. Application
integration, installed-device execution, cross-client interoperability and
protected persistence remain Planned, subject to FFI-ADR-0002's normative gates.

App integration must build only the `mobile-ffi` profile, with bindgen disabled.
Its panic-abort artifacts terminate the process on a Rust panic; error returns
are the supported refusal path. In unwinding profiles UniFFI can expose panic
text as an internal error. Panic and `expect` messages anywhere on exported paths
must never contain secret material. The production panic-freedom and runtime
security qualification conditions are carried forward normatively into
FFI-ADR-0002, Decision §6: zero panics on untrusted input or host callback
failure, explicitly scoped fail-stop OS entropy failure, and crash-consistent
restore. Acceptance of this spike does not certify future production exports.
The Rust scaffolding tests do not compile or execute Swift/Kotlin bindings and
do not test abort-on-panic behaviour. Lossy `CryptoFailure` mapping is sufficient
only for this disposable probe; the production API must implement the closed
typed mapping in FFI-ADR-0002, Decision §6. Re-measure on surface, dependency or
build-profile changes and for final post-G-04 D-G3 qualification.
