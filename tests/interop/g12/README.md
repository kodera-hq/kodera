# `G-12` 3-Way Live Confidential Interop Harness (`E2EE-1`)

Bindings-level end-to-end live interoperability harness proving that **Web (WASM + real Web discovery/backup TS modules)**, **iOS (`KoderaDomain` + `KoderaClient` + UniFFI `KoderaCrypto`)**, and **Android (`:domain` + `:client` + JNA 5.19.1 + UniFFI `io.kodera.crypto`)** interoperate against a **single live Core HTTP server** (`KODERA_E2EE_RELAY_ENABLED=true`, `DEBUG=False`) backed by PostgreSQL, with zero mocks of Core, WASM, or Rust FFI and zero `REL-10` leakage into `apps/ios/` or `apps/android/`.

> Scope note: This harness qualifies live protocol, wire-format, vault-persistence, backup/restore, and cryptographic interoperability at the client/bindings layer on macOS host runtimes (Node 22.15+ WASM, SwiftPM macOS host, JVM host). Physical iOS/Android device UI & release-archive `D-G3` binary size checks remain separate CI/device qualification gates.

## `REL-10` Isolation Design

Both `apps/ios/scripts/ci/check-app-resources.py` and `apps/android/scripts/ci/check-app-resources.py` fail CI if any manifest, source file, Gradle/SwiftPM config, or binary under `apps/ios/` or `apps/android/` references `KoderaCrypto`, `KoderaCryptoFFI`, `libkodera_rs_ffi`, `io.kodera.crypto`, or direct `net.java.dev.jna`.

Accordingly:
- All `G-12` orchestration and driver sources live strictly under `tests/interop/g12/`.
- Generated UniFFI Swift & Kotlin bindings, ephemeral SwiftPM/Gradle driver builds, redirected Android `:domain`/`:client` JAR build outputs (via Gradle `--init-script`), disposable vaults, and driver stderr logs are created strictly inside a `tempfile.TemporaryDirectory` (`$TMPDIR`) and deleted unconditionally in `finally`.
- No files or `build/` directories under `apps/ios/` or `apps/android/` are created, modified, or deleted by running this harness.

## Components

- `run_interop.py`: Orchestrator that provisions disposable PostgreSQL, boots `core_server.py`, builds `libkodera_rs_ffi.dylib` + UniFFI bindings, compiles the ephemeral iOS & Android drivers in `$TMPDIR`, executes scenarios `S1`–`S7` with per-call timeouts and file-backed stderr draining, tears down all processes/containers/temp dirs in guarded `finally` blocks, and outputs a structured JSON report.
- `core_server.py`: Real Django Core HTTP server (`config.settings.test`, `ROOT_URLCONF=config.customer_urls`, `KODERA_E2EE_RELAY_ENABLED=true`, `DEBUG=False`) receiving `DATABASE_URL` via environment (never CLI argv), using runtime-generated ephemeral RS256 OIDC keys (never committed) with 1 organisation, 1 workspace, 1 confidential channel, and 3 active memberships (`Alice` Web `org_owner`, `Bob` iOS `org_member`, `Carol` Android `org_member`).
- `drivers/web/driver.mjs`: Node 22.15+ (`--experimental-transform-types`) driver loading the real compiled `apps/web/src/features/confidential/native/kodera_rs.js` + `kodera_rs_bg.wasm`, importing real Web production exports from `confidential-discovery-http.ts` (`parseConfidentialRoomDiscovery`, `crossSigningSecurityCode`, `verifyDiscoveredDevices`) and `key-backup.worker.ts` (`parseKvkb1EnvelopeHeader`, `openBackup`, `formatRecoveryKey`), and talking over live HTTP `fetch`.
- `drivers/ios/main.swift`: Swift driver compiled inside an ephemeral `$TMPDIR` SwiftPM package referencing local `KoderaDomain` + `KoderaClient` (`CoreRequester`, `ConfidentialRelayClient`, `ConfidentialRelayCanonicalJSON`, `Kvkb1`), Apple CommonCrypto PBKDF2-SHA-512, and generated `KoderaCrypto` UniFFI bindings linked to `libkodera_rs_ffi.dylib`.
- `drivers/android/Main.kt`: Kotlin/JVM driver compiled inside an ephemeral `$TMPDIR` Gradle project referencing `:domain` + `:client` (`CoreRequester`, `ConfidentialRelayClient`, `ConfidentialCanonicalJson`, `ConfidentialDiscoveryVerification.verifyDiscoveredDevices`, `Kvkb1`), RFC 2898 PBKDF2-HMAC-SHA-512, JNA 5.19.1, and generated `io.kodera.crypto` UniFFI bindings.

## Scenario Matrix (`S1`–`S7`)

| ID | Scenario | Verified Assertions |
|---|---|---|
| **S1** | Device Registration & Verification Bundles | All 3 platforms create vaults, register devices via Core HTTP, publish KeyPackages & cross-signing bundles, run live `discoverRoom` with real Web/iOS/Android Ed25519 verification, and match byte-exact 8×4 security codes (9/9 cross-verified pairs). |
| **S2** | Room Creation & 3-Way Admission | Web admin creates confidential room (`epoch 0`), admits iOS (`epoch 1`) and Android (`epoch 2`); iOS joins via Welcome + catches up commit to `epoch 2`, Android joins at `epoch 2`. |
| **S3** | Cross-Platform Send & Decrypt (6 Directions) | `Web ↔ iOS`, `Web ↔ Android`, `iOS ↔ Android` with multi-byte French UTF-8 + emoji; exact plaintext, epoch, sequence, and `senderDeviceId` parity. |
| **S4** | Cold Restart | Complete OS process termination of iOS & Android drivers, fresh process relaunch reading only persisted disk vault files (`KMVE1`/`KDV1`/`KDH1`/`KRH1`/`KDR1`/`KRM1`/`KRY1`), verifying `unlockVault` + `restoreRoom` + durable history + unbroken 6-way post-restart messaging. |
| **S5** | Member Removal & Strict Forward Secrecy | Positive calibration decrypts a valid epoch-2 ciphertext through the exact injection path first; Web admin removes Android (`epoch 3`); iOS applies commit to `epoch 3`; Web ↔ iOS exchange epoch 3 messages; OpenMLS refuses injected epoch-3 ciphertext with exact `EpochMismatch` (metadata guard) AND refuses the same epoch-3 ciphertext with forged `epoch=2` metadata inside `group.process_message(...)` with exact `AuthenticationFailed` (cryptographic forward secrecy); Core refuses Android GET & POST strictly with HTTP `403`/`404`. |
| **S6** | Cross-Platform `KVKB1` Backup & Restore (Fenced) | Every source incarnation is genuinely closed, wiped, and tombstoned on disk before replacement restore: Web → iOS/Android (non-BMP UTF-8 passphrase @ 600k PBKDF2-SHA-512 + recovery-key mode via second source incarnation) and iOS → Web (opens fresh WASM `BrowserConfidentialDevice`, signs & cryptographically verifies Ed25519 statement) & Android; verifies pre-PBKDF2 header inspection, exact `RestoreRequired` when unfenced, and exact `InvalidBackupSecret` on wrong secret. |
| **S7** | `REL-10` Cleanliness Gate | Runs `apps/ios/scripts/ci/check-app-resources.py apps/ios` and `apps/android/scripts/ci/check-app-resources.py apps/android` confirming zero `REL-10` leakage (Release binary `D-G3` requires passing explicit release archive flags in CI). |

## Usage

```bash
python3 tests/interop/g12/run_interop.py
```

Optional flags & environment variables:
- `--report-json <path>`: write the structured JSON summary to a file.
- `KODERA_SERVER_PYTHON`: explicit Python interpreter path with `apps/server` dependencies installed.
- `KODERA_G12_DATABASE_URL`: reuse an explicit disposable PostgreSQL URL instead of starting an ephemeral Docker container.
- `KODERA_G12_PG_IMAGE`: override the Docker PostgreSQL image tag.
