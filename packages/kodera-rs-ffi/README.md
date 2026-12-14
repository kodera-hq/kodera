# Native crypto bridge spike

Status: Ephemeral UniFFI qualification surface; no application integration.

`crypto_probe` creates fresh software MLS credentials and round-trips one Megolm
message through `kodera-rs` with `native-crypto`. It returns a public device key,
ciphertext and recovered bytes. It uses a fixed synthetic scope, retains no state
and exports no private key. Inputs above the core's 65,536-byte limit fail with a
typed error. This is a build/binding probe, not a room or device enrolment API.

The core remains zero-unsafe. UniFFI 0.31.1 (MPL-2.0) owns the generated ABI and
buffer conversions in this separate crate. Review rules, size evidence and
remaining qualification gates are in [FFI-ADR-0001](docs/adr/0001-isolate-native-crypto-bridge.md).

## Reproduce

Use Rust 1.94 or later. No tool installation is performed by this package.
Choose a scratch directory outside the repository and a disposable target directory:

```bash
export CARGO_TARGET_DIR=/path/outside/repository/target
scratch=/path/outside/repository/bindings
mkdir -p "$scratch"
cargo test --locked -p kodera-rs -p kodera-rs-ffi --features kodera-rs/native-crypto
cargo clippy --locked -p kodera-rs-ffi --all-targets --all-features -- -D warnings
cargo rustc --locked -p kodera-rs --lib --features native-crypto -- --forbid unsafe_code
cargo build --locked -p kodera-rs-ffi --lib --profile mobile-ffi --target aarch64-apple-ios
xcrun strip -S -o "$scratch/libkodera_rs_ffi.a" \
  "$CARGO_TARGET_DIR/aarch64-apple-ios/mobile-ffi/libkodera_rs_ffi.a"
cargo ndk -t arm64-v8a build --locked -p kodera-rs-ffi --lib --profile mobile-ffi
cargo build --locked -p kodera-rs-ffi --lib
cargo run --locked -p kodera-rs-ffi --features bindgen --bin kodera-ffi-bindgen -- \
  generate --library "$CARGO_TARGET_DIR/debug/libkodera_rs_ffi.dylib" \
  --language swift --language kotlin --config packages/kodera-rs-ffi/uniffi.toml \
  --out-dir "$scratch" --no-format
```

During a lane campaign, all builds and full Rust test runs must additionally use
the campaign's heavy-job wrapper and assigned target directory.
The `mobile-ffi` profile inherits release and selects LTO, `opt-level = "z"`,
symbol stripping, `panic = "abort"` and one codegen unit. It leaves the workspace's
ordinary release profile unchanged. Create the scratch directory before stripping;
the extra `strip -S` removes debug data from bundled Rust standard-library objects
while retaining the public ABI symbols. Build the bindgen binary only for the host;
its feature must stay off in shipped libraries. Use the same UniFFI pin for
scaffolding and foreign bindings. Do not commit generated sources or binaries.

For subsequent Android integration, the exact approved coordinate is
`net.java.dev.jna:jna:5.19.1@aar` (also recorded in Cargo package metadata, aligned
with `io.livekit:livekit-android:2.31.0` / `livekit-ffi-android:0.13.2`).
Use a strict Gradle constraint on 5.19.1 so a transitive dependency cannot upgrade
it silently. JNA is dual licensed; select Apache-2.0 and retain its licence notices.
No Gradle dependency or mobile application is changed in this spike.
