# `G-12` 3-Way Live Confidential Interop Harness (`E2EE-1`)

End-to-end live interoperability harness proving that **Web (WASM)**, **iOS (Swift + UniFFI)**, and **Android (Kotlin/JVM + UniFFI)** interoperate against a **single live Core HTTP server** (`KODERA_E2EE_RELAY_ENABLED=true`) backed by PostgreSQL, with zero mocks of Core, WASM, or Rust FFI and zero `REL-10` leakage into `apps/ios/` or `apps/android/`.

## `REL-10` Isolation Design

Both `apps/ios/scripts/ci/check-app-resources.py` and `apps/android/scripts/ci/check-app-resources.py` fail CI if any manifest, source file, Gradle/SwiftPM config, or binary under `apps/ios/` or `apps/android/` references `KoderaCrypto`, `KoderaCryptoFFI`, `libkodera_rs_ffi`, `io.kodera.crypto`, or direct `net.java.dev.jna`.

Accordingly:
- All `G-12` orchestration and driver sources live strictly under `tests/interop/g12/`.
- Generated UniFFI Swift & Kotlin bindings, ephemeral SwiftPM/Gradle driver builds, disposable vaults, and server logs are created strictly inside a `tempfile.TemporaryDirectory` (`$TMPDIR`) and deleted unconditionally in `finally`.
- Compiled Android `:domain:jar` and `:client:jar` are copied into `$TMPDIR` and their module `build/` directories are removed before `S7` runs.

## Components

- `run_interop.py`: Orchestrator that provisions disposable PostgreSQL, boots `core_server.py`, builds `libkodera_rs_ffi.dylib` + UniFFI bindings, compiles the ephemeral iOS & Android drivers in `$TMPDIR`, executes scenarios `S1`–`S7`, tears down all processes/containers/temp dirs, and outputs a structured JSON report.
- `core_server.py`: Real Django Core HTTP server (`config.settings.e2e`, `ROOT_URLCONF=config.customer_urls`, `KODERA_E2EE_RELAY_ENABLED=1`) using runtime-generated ephemeral RS256 OIDC keys (never committed) with 1 organisation, 1 workspace, 1 confidential channel, and 3 active memberships (`Alice` Web admin, `Bob` iOS member, `Carol` Android member).
- `drivers/web/driver.mjs`: Node.js driver loading the real compiled `apps/web/src/features/confidential/native/kodera_rs.js` + `kodera_rs_bg.wasm` and WebCrypto over live HTTP `fetch`.
- `drivers/ios/main.swift`: Swift driver compiled inside an ephemeral `$TMPDIR` SwiftPM package referencing local `KoderaDomain` + `KoderaClient` (`CoreRequester`, `ConfidentialRelayClient`, `ConfidentialRelayCanonicalJSON`, `Kvkb1`), Apple CommonCrypto PBKDF2-SHA-512, and generated `KoderaCrypto` UniFFI bindings linked to `libkodera_rs_ffi.dylib`.
- `drivers/android/Main.kt`: Kotlin/JVM driver compiled inside an ephemeral `$TMPDIR` Gradle project referencing `:domain` + `:client` (`CoreRequester`, `ConfidentialRelayClient`, `ConfidentialCanonicalJson`, `Kvkb1`, `PlatformOrBundledEd25519`), RFC 2898 PBKDF2-HMAC-SHA-512, JNA 5.19.1, and generated `io.kodera.crypto` UniFFI bindings.

## Scenario Matrix (`S1`–`S7`)

| ID | Scenario | Verified Assertions |
|---|---|---|
| **S1** | Device Registration & Verification Bundles | All 3 platforms create vaults, register devices via Core HTTP, publish KeyPackages & cross-signing bundles, run live `discoverRoom` with local Ed25519 verification, and match byte-exact 8×4 security codes (9/9 cross-verified pairs). |
| **S2** | Room Creation & 3-Way Admission | Web admin creates confidential room (`epoch 0`), admits iOS (`epoch 1`) and Android (`epoch 2`); iOS joins via Welcome + catches up commit to `epoch 2`, Android joins at `epoch 2`. |
| **S3** | Cross-Platform Send & Decrypt (6 Directions) | `Web ↔ iOS`, `Web ↔ Android`, `iOS ↔ Android` with multi-byte French UTF-8 + emoji; exact plaintext, epoch, sequence, and `senderDeviceId` parity. |
| **S4** | Cold Restart | Complete OS process termination of iOS & Android drivers, fresh process relaunch reading only persisted disk vault files (`KMVE1`/`KDV1`/`KDH1`/`KRH1`/`KDR1`/`KRM1`/`KRY1`), verifying `unlockVault` + `restoreRoom` + durable history + unbroken 6-way post-restart messaging. |
| **S5** | Member Removal & Forward Secrecy | Web admin removes Android (`epoch 3`); iOS applies commit to `epoch 3`; Web ↔ iOS exchange epoch 3 messages; Core withholds epoch 3 & refuses Android stale-epoch sends; OpenMLS refuses decryption when epoch 3 ciphertext is fed directly to Android. |
| **S6** | Cross-Platform `KVKB1` Backup & Restore | Web → iOS & Android (non-BMP UTF-8 passphrase @ 600k PBKDF2-SHA-512 + recovery-key mode) and iOS → Web & Android (non-BMP UTF-8 passphrase), pre-PBKDF2 header inspection, preserved signing key & exact 8×4 security code, plus negative guardrails (`RestoreRequired` when unfenced, `InvalidBackupSecret` on wrong secret). |
| **S7** | `REL-10` & `D-G3` Cleanliness Gate | Runs `apps/ios/scripts/ci/check-app-resources.py apps/ios` and `apps/android/scripts/ci/check-app-resources.py apps/android` confirming zero leakage. |

## Usage

```bash
python3 tests/interop/g12/run_interop.py
```

Optional flags & environment variables:
- `--report-json <path>`: write the structured JSON summary to a file.
- `KODERA_SERVER_PYTHON`: explicit Python interpreter path with `apps/server` dependencies installed.
- `KODERA_G12_DATABASE_URL`: reuse an explicit disposable PostgreSQL URL instead of starting an ephemeral Docker container.
- `KODERA_G12_PG_IMAGE`: override the Docker PostgreSQL image tag.
