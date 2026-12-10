# ADR-0001: Isolate generated native crypto bindings from the safe Rust core

**Status:** Proposed
**Deciders:** the maintainers; bridge, boundary and size ceiling authorised by the project owner

## Context

The native clients need the same cryptographic engines as the browser.
`kodera-rs` provides them behind `native-crypto` and retains
`#![forbid(unsafe_code)]`. Its empty `uniffi-bindings` feature supplies no ABI.
The project owner's D-G1, D-G2 and D-G3 decisions select UniFFI with pinned
Android JNA, a separate bridge crate, and an incremental ceiling of 20,000,000
bytes per platform (Android per ABI, iOS after thinning). This record remains
Proposed for review of the concrete boundary and spike evidence.

## Decision

Keep all first-party native FFI exports and generated unsafe conversions in
`packages/kodera-rs-ffi`. Depend on the safe core with `native-crypto`; do not
weaken its lint, move cryptography into adapters or enable its empty binding
feature. Pin UniFFI to `=0.31.1` (MPL-2.0). Generate Swift and Kotlin together
using that version. Swift uses the C ABI directly; Kotlin uses exactly
`net.java.dev.jna:jna:5.18.1@aar`, with a strict version constraint when integrated.
JNA offers Apache-2.0 OR LGPL-2.1-or-later; select Apache-2.0 and preserve notices
([upstream licence](https://github.com/java-native-access/jna/blob/5.18.1/LICENSE)).

The spike exports only an ephemeral probe: create software MLS credentials,
encrypt/decrypt one Megolm message with a synthetic scope, return public data.
Private keys remain in Rust and no persistent object is exported. This is not
the future room API, authenticated key delivery or secure storage. Plaintext
copies cross the ABI and have no guaranteed physical erasure.

Review every new export and UniFFI upgrade for ABI ownership, lengths, error
mapping, panic behaviour, secret lifetime and generated output changes. No
handwritten `unsafe` is admitted without a separately justified safety contract
and dedicated security review. Never copy generated exports into the core.
Upstream dependencies can contain unsafe code; this exception scopes first-party
source and does not claim that the entire dependency graph is unsafe-free.

The `core_keeps_unsafe_forbidden` test guards the core's crate-level lint, and
the scaffolding tests exercise actual generated entry points and owned buffers.
The proposed G-02 CI job must run these tests plus compile the core with
`--forbid unsafe_code`. Workflow changes remain deferred for product-owner
approval; the job proposal is in the lane handback, not in a workflow file.

## Options considered

| Option | Assessment |
| --- | --- |
| UniFFI + pinned JNA | Selected by D-G1. One generated Swift/Kotlin schema and buffer/error protocol; adds Android JNA and generated unsafe code to audit. |
| C ABI + manual JNI | Avoids JNA, but requires handwritten ownership, JNI references, exception mapping and two binding layers. More unsafe code and maintenance; rejected by D-G1. |
| Put UniFFI in the core | Violates D-G2 and the core's zero-unsafe contract; rejected. |
| Separate Swift/Kotlin crypto | Duplicates protocol logic and breaks the shared-engine objective; rejected. |

## Size evidence

Status: Measured locally on 2026-12-10; spike artifacts only.

The workspace's `mobile-ffi` profile inherits release with LTO,
`opt-level = "z"`, `strip = "symbols"`, `panic = "abort"`, `codegen-units = 1`.
The host bindgen feature is disabled for platform builds. Only the installed
`aarch64-apple-ios` and `aarch64-linux-android` device targets are measured.
Android uses cargo-ndk 4.1.2 and NDK 27.1.12297006. Rust is 1.94.1.

| Artifact | Raw bytes | Comparison with 20,000,000 bytes |
| --- | ---: | --- |
| iOS device arm64 static archive, before extra strip | 47,620,384 | Build archive, not the thinned/stripped measure |
| iOS device arm64 static archive, after `xcrun strip -S` | 11,896,608 | Below cap; 8,103,392 bytes remain before other shares |
| Android arm64-v8a stripped `.so` | 1,038,144 | Below cap, excluding JNA |
| JNA 5.18.1 entire downloaded AAR (ZIP, all bundled ABIs) | 522,677 | Dependency download size, not app delta |
| JNA arm64-v8a `libjnidispatch.so`, uncompressed | 176,520 | One ABI's native share |
| JNA `classes.jar`, uncompressed from AAR | 220,845 | Before DEX conversion/shrinking |
| Android arm64 bridge + JNA native + classes.jar | 1,435,509 | Artifact proxy below cap; excludes packaging and LiveKit |
| Android armeabi-v7a / x86_64 bridge | Unmeasured | Rust targets absent; no targets installed in this lane |

The iOS archive already contains only arm64 (`xcrun lipo -archs`); no universal
archive or simulator contribution is counted. `strip -S` is required in addition
to the Cargo profile because bundled standard-library objects contain debug
data. `nm` confirms the generated probe and checksum exports survive stripping.
Android's ELF header confirms AArch64 and its dynamic symbol table retains the
same exports. No XCFramework or installed app was built.

Reproduce the two builds using the [package commands](../../README.md), then
measure with `stat -f '%z'`. Retrieve the pinned AAR from
[Maven Central](https://repo.maven.apache.org/maven2/net/java/dev/jna/jna/5.18.1/jna-5.18.1.aar)
and read ZIP entry `file_size` for the JNA native/class values. SHA-256:

```text
iOS stripped archive: 6167812be58a82a6757ece03e6b7b3ebedc17b8a409e2bff69eb116ff2f5c617
Android arm64 .so:    0b2dc5e394d846824117097b9ae9e8ed8d413feb61645383a5bac8b7b8c9ef37
JNA AAR:             7f053e3ec99e14dd71259c82c1c8a02738d64a13c31226b2acc170f3060951e0
```

LiveKit's share is not measured here. Static archive bytes are not an installed
app delta: final linking, dead stripping, platform frameworks, JNA classes and
packaging change the result. A minimal surface also lets LTO discard core paths
that the full room API will retain. G-03 must measure the final combined app
delta and cannot treat this spike as proof of the complete 20 MB budget.

## Consequences

The core's safety boundary is preserved and native bridge generation becomes
reproducible without installing a bindgen command globally. Bindgen's optional
transitive dependencies stay out of mobile builds. Generated bindings and
artifacts are disposable external scratch output, never versioned.

Application integration, simulator slices/XCFramework assembly, installed-device
execution, cross-client interoperability, protected persistence and the dedicated
security audit remain Deferred. Panic-abort release artifacts terminate the
process on a Rust panic; error returns are the supported refusal path. Re-measure
on surface, dependency or build-profile changes and before approving G-03.
