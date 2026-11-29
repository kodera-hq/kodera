# Releasing `@kodera/design-tokens`

Status: Active (`@kodera/design-tokens` `0.8.0` in `kodera-hq/kodera`)

There is no external npm registry publication: `package.json` is `private: true`, and `@kodera/design-tokens` lives inside `packages/design-tokens/` of the `kodera-hq/kodera` monorepo (because the repository root `package.json` is the `kodera-monorepo` workspace root, consumers do not install a root git-URL dependency).

Consumers adopt each version in two ways:
1. **In-monorepo consumers (`apps/web`, `apps/ios`, `apps/android`)**: Workspace packages declare `"@kodera/design-tokens": "0.8.0"` in `package.json` (`check:drift` verifies `packages/design-tokens/dist/`). Native targets copy the generated SwiftUI/Compose bindings (`apps/ios/App/Generated/KoderaTokens.swift` and `apps/android/app/src/main/kotlin/io/kodera/tokens/KoderaTokens.kt`) and update their `producerCommit` + SHA-256 provenance manifests (`apps/ios/App/Generated/TokenProvenance.json` and `apps/android/app/src/main/assets/provenance/tokens.json`), verified in CI by `python3 scripts/ci/check-native-tokens.py`.
2. **Operations monorepo (`kodera-hq/kodera-ops` — `landing`, `staff-admin`, `keycloak-ops`)**: `kodera-ops` syncs the `packages/design-tokens/` directory from a merged `kodera-hq/kodera` `main` commit (`file:../packages/design-tokens`) and pins the exact upstream commit SHA, git tree SHA, and per-file SHA-256 digest manifest in `scripts/ci/design-tokens.lock.json` (`python3 scripts/ci/check-design-tokens-sync.py`).

## Before merging a version bump

All of the following must hold on the pull request and on `main`:

1. **`npm --workspace @kodera/design-tokens test` is green.** CI does not run `npm run build` before testing: the drift gate asserts the committed `dist/` equals a fresh build, and building first would make that assertion vacuous.
2. **`dist/` is regenerated and drift-clean.** `(cd packages/design-tokens && npm run build) && git status --porcelain` prints nothing.
3. **The contrast register has been read**, not just run. `npm --workspace @kodera/design-tokens run check:contrast` prints the table; every `ALLOWED` and `EXEMPT` row in `contrast-known-failures.json` carries a reason and the decision it records.
4. **The decider is named.** Every pull request that changes what a consumer renders — whether in `tokens.json` or in `scripts/lib/spec.mjs` (`pageGradient`, `focusRing`, or any future `SPEC` constant) — names the decider in the pull request description or in `CHANGELOG.md` (`ADR-0002`).
5. **The version, `CHANGELOG.md`, and native provenance pins match before merge.** `package.json` `version` follows SemVer against emitted outputs: renaming or removing a token, CSS variable, or preset key is a **major**; a deprecation keeps the old name resolving for one minor; a value change or additive token is a **minor**. Update in-monorepo workspace consumer `"@kodera/design-tokens"` version pins in the same pull request; when `tokens.json` changes, commit `tokens.json` + `dist/` first on the PR branch, then in a follow-up commit on the same PR update the iOS/Android generated copies and set `producerCommit` in both provenance manifests to that token commit (integrating via merge commit so `producerCommit` stays reachable on `main`), and verify `python3 scripts/ci/check-native-tokens.py` before merging.

## Syncing downstream (`kodera-hq/kodera-ops`)

Once the `@kodera/design-tokens` pull request merges to `kodera-hq/kodera` `main`:

1. Copy `packages/design-tokens/` from that merged `kodera-hq/kodera` `main` commit into `kodera-ops/packages/design-tokens/`.
2. Write `kodera-ops/scripts/ci/design-tokens.lock.json` by redirecting stdout from `--print-lock`: `python3 scripts/ci/check-design-tokens-sync.py --print-lock --commit <kodera-main-sha> --tree <design-tokens-tree-sha> > scripts/ci/design-tokens.lock.json`, then verify `python3 scripts/ci/check-design-tokens-sync.py --upstream /path/to/kodera-monorepo`.
3. Run the token-resolution, contrast, and typography gates across `landing`, `staff-admin`, and `keycloak-ops` in a dedicated `kodera-ops` pull request.
