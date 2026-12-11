# Working in the Kodera Monorepo (`AGENTS.md`)

Status: Active

This file defines repository-wide engineering, security, and contribution rules for human contributors and automated coding assistants working in `kodera-hq/kodera`. Per-package `AGENTS.md` files (where present) add local invariants and never weaken the rules below.

## Repository Layout

- `apps/web/` — `@kodera/web` customer & workspace web client (`Apache-2.0`).
- `apps/desktop/` — `@kodera/desktop` origin-fenced `tao`/`wry` native desktop host with Tauri-compatible IPC: `kodera://` and `matrix:` deep-links, system tray and opt-in Push-to-Talk, loopback OIDC primitives, notifications, persistent OS keychain backend (`security` / `secret-tool` / `PasswordVault`) with zeroized RAM cache, and the automated self-host stack deployment wizard; installed-package keychain qualification and notarised installers await operator signing (`Apache-2.0`).
- `apps/ios/` — Native SwiftUI iOS client (`Apache-2.0`).
- `apps/android/` — Native Kotlin / Jetpack Compose Android client (`Apache-2.0`).
- `apps/server/` — `kodera-server` Django 6 control plane, room-access, and tenant agent (`AGPL-3.0-or-later`).
- `packages/kodera-rs/` — Shared zero-unsafe Rust core: `UuidV7`, device identity traits, OpenMLS seam, `#proximity` frame codec (`Apache-2.0`).
- `packages/kodera-rs-ffi/` — Isolated UniFFI native crypto bridge; generated ABI code is the sole first-party `unsafe` exception ([FFI-ADR-0001](packages/kodera-rs-ffi/docs/adr/0001-isolate-native-crypto-bridge.md)) (`Apache-2.0`).
- `packages/design-tokens/` — `@kodera/design-tokens` single source of truth for colour, typography, and motion (`Apache-2.0`).
- `packages/api-contract/` — `@kodera/api-contract` canonical OpenAPI 3.1 contracts (`Apache-2.0`).
- `packages/extension-sdk/` — `@kodera/extension-sdk` signed webhook, slash-command & sandboxed widget SDK (`Apache-2.0`).
- `packages/create-kodera-extension/` — `create-kodera-extension` zero-dependency CLI scaffolder for extensions and widgets (`Apache-2.0`).
- `packages/create-kodera/` — `create-kodera` configuration generator; its Compose assets are a checked copy of `deploy/community/` (`Apache-2.0`).
- `packages/synapse-policy/` — Matrix Synapse room-policy module (`AGPL-3.0-or-later`).
- `extensions/` — Starter and community extensions, each a reference implementation; `extensions/catalog.json` is generated from their manifests (`Apache-2.0`).
- `deploy/community/` — Single-node self-hosted Docker Compose profile (`Apache-2.0`); it brings no identity provider (`KODERA_AUTH_TRUST`, see its README).
- `docs/` — RFCs (`docs/rfcs/`), specifications (`docs/specs/`), frozen mobile bundle specifications ([`docs/mobile/specs/`](docs/mobile/specs/README.md)), implementation reviews (`docs/reviews/`) and the index of every ADR (`docs/adr/README.md`). An ADR stays in its package and is cited across packages by its prefixed identifier (`SRV-ADR-0003`).
- `ee/` — Commercial Enterprise Edition (`LicenseRef-Kodera-EE`, Copyright Samouraï Coop).

## Non-Negotiable Engineering Rules

1. **Language:** English for all code, comments, documentation, commit messages, pull requests, and issues. French (and other locales) lives strictly in user-facing message catalogues.
2. **Design System:** Never hardcode hex colours, raw spacing, or font stacks in client UI code. Always consume `@kodera/design-tokens`.
3. **Secrets & Environment:** Never commit `.env` files, private keys, certificates, or live customer/tenant identifiers. Only `.env.example` templates with placeholder values belong in version control. `apps/server/config/environment.py` enforces `ADMITTED_SECRET_NAMES` at startup (ADR-0003).
4. **Branch & PR Hygiene:** Never push directly to `main`. Open a feature branch (`feat/`, `fix/`, `chore/`, `docs/`) and submit a pull request with a clear specification, acceptance criteria, and test evidence.
5. **Commit Messages & Vendor Neutrality:** Write a concise single-line `why`-focused commit subject. Never add co-author attribution trailers, generator footers, or automated-assistant vendor names anywhere in code, docs, filenames, commits, branches, or PR bodies. Run `python3 .github/scripts/check-vendor-attribution.py .` before every push.
6. **Safety & Supply Chain:** `#![forbid(unsafe_code)]` is enforced in Rust workspace crates (`packages/kodera-rs`, `apps/desktop/src-tauri`). Only UniFFI-generated bridge code in `packages/kodera-rs-ffi` is excepted, under [FFI-ADR-0001](packages/kodera-rs-ffi/docs/adr/0001-isolate-native-crypto-bridge.md) and Security Maintainer review; handwritten adapters remain safe Rust. GitHub Actions workflows pin third-party actions to full 40-character commit SHAs with minimal `permissions: contents: read`.
7. **Status Headers Over Deadlines:** Use `Status:` headers in architectural and specification documents rather than speculative calendar deadlines. A document states what the repository contains; anything else is marked `Planned` or `Deferred`. The authoritative roadmap is this repository's issues and GitHub Project.
