# G-03 native bridge packaging and size provenance

Status: Recorded 2026-12-14 spike measurements; final D-G3 app qualification Planned.

This record preserves the packaging run supplied for ratification. It is not a
new measurement of the ratification checkout. Source and command references were
checked against `main@2905eae4`. The run used `rustc 1.94.1`, `cargo-ndk 4.1.2`,
Android NDK `27.1.12297006`, UniFFI `0.31.1`, and the `mobile-ffi` profile
(`Cargo.toml:23-29`: LTO, size optimisation, symbol stripping, one codegen unit,
`panic = "abort"`). No generated bindings or binary artifacts are versioned here.

## Reproduce the packaging

Run from the repository root with Xcode command-line tools, the named Rust targets,
and the pinned NDK/cargo-ndk already installed. Use a disposable build directory:

```bash
export CARGO_TARGET_DIR="$(mktemp -d)"
export ANDROID_NDK_HOME="${ANDROID_SDK_ROOT}/ndk/27.1.12297006"
rustc --version --verbose
cargo ndk --version
cat "$ANDROID_NDK_HOME/source.properties"

cargo rustc --locked -p kodera-rs-ffi --lib --no-default-features --profile mobile-ffi --target aarch64-apple-ios --crate-type staticlib
xcrun strip -S -o "$CARGO_TARGET_DIR/ios.stripped.a" \
  "$CARGO_TARGET_DIR/aarch64-apple-ios/mobile-ffi/libkodera_rs_ffi.a"
mv "$CARGO_TARGET_DIR/ios.stripped.a" \
  "$CARGO_TARGET_DIR/aarch64-apple-ios/mobile-ffi/libkodera_rs_ffi.a"

cargo rustc --locked -p kodera-rs-ffi --lib --no-default-features --profile mobile-ffi --target aarch64-apple-ios-sim --crate-type staticlib
xcrun strip -S -o "$CARGO_TARGET_DIR/sim.stripped.a" \
  "$CARGO_TARGET_DIR/aarch64-apple-ios-sim/mobile-ffi/libkodera_rs_ffi.a"
mv "$CARGO_TARGET_DIR/sim.stripped.a" \
  "$CARGO_TARGET_DIR/aarch64-apple-ios-sim/mobile-ffi/libkodera_rs_ffi.a"

cargo ndk -t arm64-v8a --platform 23 build --locked -p kodera-rs-ffi --lib --no-default-features --profile mobile-ffi
cargo ndk -t armeabi-v7a --platform 23 build --locked -p kodera-rs-ffi --lib --no-default-features --profile mobile-ffi
cargo ndk -t x86_64 --platform 23 build --locked -p kodera-rs-ffi --lib --no-default-features --profile mobile-ffi
for target in aarch64-linux-android armv7-linux-androideabi x86_64-linux-android; do
  "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/darwin-x86_64/bin/llvm-strip" \
    --strip-unneeded "$CARGO_TARGET_DIR/$target/mobile-ffi/libkodera_rs_ffi.so"
  stat -f '%z' "$CARGO_TARGET_DIR/$target/mobile-ffi/libkodera_rs_ffi.so"
  shasum -a 256 "$CARGO_TARGET_DIR/$target/mobile-ffi/libkodera_rs_ffi.so"
done
```

The NDK `llvm-strip` prebuilt host directory depends on the host OS/NDK layout:
`darwin-x86_64` on macOS, `linux-x86_64` on Linux CI.

These are the build/strip operations in
`.github/workflows/ci-native-crypto-bridge.yml:60-90`, extended to the simulator
and three Android ABIs. CI explicitly selects Rust `+1.94.0`; the recorded local
run selected `1.94.1`. Record the selected toolchain when comparing results.
The pure `--crate-type staticlib` invocation permits static-library LTO rather
than reusing the initial mixed rlib/staticlib/cdylib archive.

Generate both bindings with the pinned host-only generator before packaging:

```bash
mkdir -p "$CARGO_TARGET_DIR/bindings"
cargo build --locked -p kodera-rs-ffi --lib
cargo run --locked -p kodera-rs-ffi --features bindgen --bin kodera-ffi-bindgen -- \
  generate --library "$CARGO_TARGET_DIR/debug/libkodera_rs_ffi.dylib" \
  --language swift --language kotlin --config packages/kodera-rs-ffi/uniffi.toml \
  --out-dir "$CARGO_TARGET_DIR/bindings" --no-format
xcodebuild -create-xcframework \
  -library "$CARGO_TARGET_DIR/aarch64-apple-ios/mobile-ffi/libkodera_rs_ffi.a" \
  -headers "$CARGO_TARGET_DIR/bindings" \
  -library "$CARGO_TARGET_DIR/aarch64-apple-ios-sim/mobile-ffi/libkodera_rs_ffi.a" \
  -headers "$CARGO_TARGET_DIR/bindings" \
  -output "$CARGO_TARGET_DIR/KoderaCryptoFFI.xcframework"
ditto -c -k --keepParent "$CARGO_TARGET_DIR/KoderaCryptoFFI.xcframework" \
  "$CARGO_TARGET_DIR/KoderaCryptoFFI.xcframework.zip"
mkdir -p "$CARGO_TARGET_DIR/aar/jni"
for pair in arm64-v8a:aarch64-linux-android armeabi-v7a:armv7-linux-androideabi x86_64:x86_64-linux-android; do
  abi="${pair%%:*}"
  target="${pair#*:}"
  mkdir -p "$CARGO_TARGET_DIR/aar/jni/$abi"
  cp "$CARGO_TARGET_DIR/$target/mobile-ffi/libkodera_rs_ffi.so" \
    "$CARGO_TARGET_DIR/aar/jni/$abi/libkodera_rs_ffi.so"
done
printf '%s\n' '<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="io.kodera.crypto" />' \
  > "$CARGO_TARGET_DIR/aar/AndroidManifest.xml"
(cd "$CARGO_TARGET_DIR/aar" && zip -qr ../kodera-crypto-representative.aar .)
```

Production G-04/D-G3 XCFramework assembly MUST stage only `*.h` and
`module.modulemap` into a dedicated `-headers` directory, never `.swift` or
`.kt` sources. The commands above preserve the historical 2026-12-14 run.

The representative AAR is a packaging proxy of the native slices, not a
published Android library with compiled Kotlin bindings. Sum regular-file byte
lengths for the XCFramework; use archive file length for ZIP/AAR sizes. Xcode,
generated-header layout and ZIP metadata/compression affect container totals;
the recorded totals below are observations, not reproducible-build hash claims.

## Recorded measurements

| iOS artifact | Bytes | Interpretation |
| --- | ---: | --- |
| `aarch64-apple-ios` stripped `libkodera_rs_ffi.a` | 1,411,528 | 1.35 MiB, pure staticlib LTO |
| `aarch64-apple-ios-sim` stripped `libkodera_rs_ffi.a` | 1,405,624 | Simulator slice, excluded from device app delta |
| Two-slice `KoderaCryptoFFI.xcframework` | 2,859,725 | Sum of packaged file lengths |
| XCFramework ZIP | 916,001 | Compressed distribution proxy |

| Android stripped `libkodera_rs_ffi.so` ABI | Bytes | SHA-256 |
| --- | ---: | --- |
| `arm64-v8a` | 1,037,808 | `d8b3d156e956dbd63b54af27f18e40c022b283f65f781d3c8383064478d4ef6a` |
| `armeabi-v7a` | 687,268 | `6de4412e017c0f0ab2504c37ecbf16e8d5ea475d8fb097ff67554834ac21cb05` |
| `x86_64` | 1,164,064 | `33b0e540628199c45a7339fe66c1807c3f9789a67d504ebcb4ae022e96bc4fdf` |

The three-ABI representative AAR measured **1,334,634 bytes**.

## JNA pin alignment

The approved coordinate is `net.java.dev.jna:jna:5.19.1@aar`, with Gradle
`strictly("5.19.1")` at integration. It supersedes the initial 2026-12-10
`5.18.1@aar` baseline and anticipates a shared runtime with the planned LiveKit
bridge. Neither LiveKit nor JNA is currently declared in
`apps/android/app/build.gradle.kts:102-123` on `main@2905eae4`; alignment is an
integration requirement, not a claim about a present transitive app dependency.

The recorded Maven Central verification used the
[`5.19.1` AAR](https://repo.maven.apache.org/maven2/net/java/dev/jna/jna/5.19.1/jna-5.19.1.aar):

| Item | Bytes |
| --- | ---: |
| Downloaded AAR | 525,093 |
| Uncompressed `classes.jar` | 223,133 |
| Uncompressed `jni/arm64-v8a/libjnidispatch.so` | 176,520 |

AAR SHA-256: `b57125cb7d16253f0d65a80f7d3a4c3664effa711b8bdbb7f87fb572ce1624ed`.
To repeat, download that exact coordinate, run `shasum -a 256` and
`stat -f '%z'`, and inspect ZIP entry `file_size` with Python's standard-library
`zipfile.ZipFile`; do not confuse compressed entry size with uncompressed size.

## Limits of this evidence

These are **spike-only lower bounds**: `crypto_probe` links discard full MLS and
room paths. They **do not prove final D-G3**, the **20,000,000 incremental bytes
per platform** budget (Android per shipped ABI, iOS after thinning). Neither a
static archive, a representative AAR nor the current CI artifact ceiling check
measures the combined installed app delta.

After G-04 deletes the probe and supplies the production room surface, remeasure
with final app integration: compare otherwise identical release apps with and
without the bridge, including final linking, stripping, JNA/DEX/R8, frameworks,
and shared-runtime effects. Preserve tool versions, hashes, per-ABI/thinned
results and baseline configuration. This remains a mandatory production gate
under [FFI-ADR-0002](adr/0002-production-confidential-ffi-and-vault-boundary.md).
