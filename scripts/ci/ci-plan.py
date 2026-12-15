#!/usr/bin/env python3
"""Decide which CI areas run for a change, from the paths it touches.

Prints `area=true|false` lines for $GITHUB_OUTPUT. When the base cannot be
resolved (an all-zero `before` on a new branch, a force-push, a shallow clone),
every area runs: a plan that cannot look must not skip.

    python3 scripts/ci/ci-plan.py --base SHA --head SHA
    python3 scripts/ci/ci-plan.py --selftest
"""

from __future__ import annotations

import argparse
import os
import re
import subprocess
import sys
import tempfile
from unittest.mock import patch

# Any change to the orchestrator, the plan or the aggregate check runs everything.
SHARED = (
    r"\.github/workflows/ci\.yml$|scripts/ci/ci-plan\.py$"
    r"|scripts/ci/check-ci-aggregate\.py$|scripts/ci/check-licenses\.py$"
    r"|scripts/ci/check-zero-secret-pr-ci\.py$"
)

AREAS: dict[str, str] = {
    "server": r"apps/server/|packages/api-contract/|packages/synapse-policy/|deploy/community/|ee/"
    r"|scripts/ci/smoke-community-ingress\.py$|scripts/ci/check-community-deploy\.py$|scripts/ci/check-publish-images-workflow\.py$"
    r"|docs/self-hosting/kodera-ctl-and-webrtc-probe\.md$"
    r"|\.github/workflows/(ci-server|publish-images)\.yml$|\.nvmrc$",
    "web": r"\.nvmrc$|package\.json$|package-lock\.json$|apps/web/|apps/server/|packages/design-tokens/"
    r"|packages/api-contract/|packages/create-kodera/|packages/create-kodera-extension/|packages/extension-sdk/|packages/kodera-rs/vectors/"
    r"|extensions/|scripts/ci/check-web-e2e-shard-report\.py$|\.github/workflows/ci-web\.yml$",
    "rust": r"Cargo\.toml$|Cargo\.lock$|rust-toolchain(\.toml)?$|packages/kodera-rs/|packages/kodera-rs-ffi/|apps/desktop/"
    r"|apps/web/server/static\.mjs$|deploy/community/docker-compose\.yml$"
    r"|packages/create-kodera/assets/docker-compose\.yml$"
    r"|security/|scripts/ci/qualify-glib-iterator\.py$"
    r"|security/cargo-advisory-allowlist\.json$|scripts/ci/check-cargo-advisories\.py$"
    r"|apps/web/tests/wasm/|apps/web/src/features/confidential/local-state\.ts$"
    r"|apps/web/src/features/confidential/(?:native/|(?:device-http-record|device-cas-host|device-worker-protocol|device-worker-client|device\.worker)\.ts$)"
    r"|apps/web/native-generated/|apps/web/scripts/check-native-generated(\.selftest)?\.mjs$"
    r"|apps/web/tests/worker-device/"
    r"|scripts/ci/build-wasm-browser-proof(-selftest)?\.py$|package(-lock)?\.json$|apps/web/package\.json$"
    r"|scripts/ci/(check-release-workflow\.py|assemble-release-sbom\.py|package-desktop-release\.mjs)$"
    r"|\.nvmrc$|\.github/workflows/(ci-rust-desktop|ci-native-crypto-bridge|release-binaries)\.yml$",
    "ios": r"apps/ios/|packages/kodera-rs/|packages/design-tokens/"
    r"|scripts/ci/(check-native-tokens|check-release-workflow|assemble-release-sbom)\.py$"
    r"|\.github/workflows/(ci-ios|release-binaries)\.yml$",
    "android": r"apps/android/|packages/kodera-rs/|packages/design-tokens/"
    r"|apps/ios/fixtures/(?:matrix-room-ids|kvkb1-web-v1)\.tsv$"
    r"|scripts/ci/(check-native-tokens|check-release-workflow|package-android-release|assemble-release-sbom)\.py$"
    r"|scripts/ci/export-android-runtime\.init\.gradle\.kts$"
    r"|scripts/release/upload-play-internal\.py$"
    r"|\.github/workflows/(ci-android|release-binaries)\.yml$",
}


def plan(paths: list[str] | None) -> dict[str, bool]:
    if paths is None:
        return {area: True for area in AREAS}
    shared = re.compile(f"^(?:{SHARED})")
    if any(shared.match(p) for p in paths):
        return {area: True for area in AREAS}
    return {
        area: any(re.match(f"^(?:{pattern})", p) for p in paths) for area, pattern in AREAS.items()
    }


def changed_paths(base: str, head: str) -> list[str] | None:
    if not base or set(base) == {"0"}:
        return None
    for ref in (base, head):
        probe = subprocess.run(
            ["git", "cat-file", "-e", f"{ref}^{{commit}}"], capture_output=True, check=False
        )
        if probe.returncode != 0:
            return None
    diff = subprocess.run(
        ["git", "diff", "--name-only", "--no-renames", "-z", base, head], capture_output=True, check=False
    )
    if diff.returncode != 0:
        return None
    return [os.fsdecode(path) for path in diff.stdout.split(b"\0") if path]


def selftest() -> None:
    # Exercise Git's actual quoting defaults, including deletes, tabs, newlines and Unicode.
    with tempfile.TemporaryDirectory() as folder:
        def git(*args):
            return subprocess.run(["git", "-C", folder, *args], check=True, capture_output=True).stdout
        git("init", "-q", "--initial-branch=fix/path-fixture")
        names = ["apps/server/migrations/0099_é\t\n.py", "apps/web/é.ts",
                 "packages/kodera-rs/é.rs", "apps/ios/é.swift", "apps/android/é.kt"]
        for name in names:
            path = os.path.join(folder, name)
            os.makedirs(os.path.dirname(path), exist_ok=True)
            with open(path, "wb") as stream:
                stream.write(b"before")
        git("add", "--all")
        git("-c", "commit.gpgsign=false", "-c", "core.hooksPath=/dev/null", "-c", "user.name=Fixture", "-c", "user.email=fixture@example.test", "commit", "-qm", "fixture")
        base = git("rev-parse", "HEAD").decode().strip()
        os.unlink(os.path.join(folder, names[0]))
        for name in names[1:]:
            with open(os.path.join(folder, name), "wb") as stream:
                stream.write(b"after")
        added = "apps/server/migrations/0100_新.py"
        with open(os.path.join(folder, added), "wb") as stream:
            stream.write(b"added")
        git("add", "--all")
        git("-c", "commit.gpgsign=false", "-c", "core.hooksPath=/dev/null", "-c", "user.name=Fixture", "-c", "user.email=fixture@example.test", "commit", "-qm", "change")
        head = git("rev-parse", "HEAD").decode().strip()
        original_run = subprocess.run
        with patch.object(subprocess, "run", side_effect=lambda args, **kw: original_run(
            ["git", "-C", folder, *args[1:]], **kw
        )):
            paths = changed_paths(base, head)
        if paths is None or set(paths) != set(names + [added]):
            raise SystemExit(f"ci-plan path fixture failed: {paths!r}")
        if not all(plan(paths).values()):
            raise SystemExit("ci-plan missed an area")
        if not plan([names[0]])["server"]:
            raise SystemExit("ci-plan missed deleted server file")

    with tempfile.TemporaryDirectory() as folder:
        def git(*args):
            return subprocess.run(["git", "-C", folder, *args], check=True, capture_output=True).stdout
        git("init", "-q", "--initial-branch=fix/rename-fixture")
        source = "apps/server/migrations/0099_move.py"
        destination = "notes/moved.py"
        os.makedirs(os.path.join(folder, "apps/server/migrations"))
        os.makedirs(os.path.join(folder, "notes"))
        with open(os.path.join(folder, source), "w") as stream:
            stream.write("migration fixture")
        def commit(message):
            git("add", "--all")
            git("-c", "commit.gpgsign=false", "-c", "core.hooksPath=/dev/null",
                "-c", "user.name=Fixture", "-c", "user.email=fixture@example.test",
                "commit", "-qm", message)
            return git("rev-parse", "HEAD").decode().strip()
        base = commit("source")
        git("mv", source, destination)
        head = commit("move")
        original_run = subprocess.run
        with patch.object(subprocess, "run", side_effect=lambda args, **kw: original_run(
            ["git", "-C", folder, *args[1:]], **kw
        )):
            paths = changed_paths(base, head)
        if paths is None or set(paths) != {source, destination}:
            raise SystemExit(f"ci-plan rename fixture failed: {paths!r}")
        if not plan(paths)["server"]:
            raise SystemExit("cross-area rename skipped source checks")

    raw = b"apps/server/migrations/invalid-\xff.py"
    with patch.object(subprocess, "run", side_effect=[
        subprocess.CompletedProcess([], 0), subprocess.CompletedProcess([], 0),
        subprocess.CompletedProcess([], 0, stdout=raw + b"\0"),
    ]):
        paths = changed_paths("base", "head")
    if not paths or os.fsencode(paths[0]) != raw or not plan(paths)["server"]:
        raise SystemExit("ci-plan raw path fixture failed")

    def expect(**overrides: bool) -> dict[str, bool]:
        out = dict.fromkeys(AREAS, False)
        out.update(overrides)
        return out

    cases: list[tuple[str, list[str] | None, dict[str, bool]]] = [
        ("ingress smoke reaches server", ["scripts/ci/smoke-community-ingress.py"],
         expect(server=True)),
        ("self-hosting CLI examples reach server", ["docs/self-hosting/kodera-ctl-and-webrtc-probe.md"],
         expect(server=True)),
        ("scaffolder reaches web", ["packages/create-kodera/index.mjs"],
         expect(web=True)),
        ("extension scaffolder reaches web", ["packages/create-kodera-extension/src/cli.ts"],
         expect(web=True)),
        ("canonical contract reaches server and web", ["packages/api-contract/core-api.openapi.yaml"],
         expect(server=True, web=True)),
        ("contract checker reaches server and consumer", ["apps/server/contracts/check-contract-change.sh"],
         expect(server=True, web=True)),
        ("static server reaches desktop CSP tests", ["apps/web/server/static.mjs"],
         expect(web=True, rust=True)),
        ("Community Compose reaches desktop policy tests", ["deploy/community/docker-compose.yml"],
         expect(server=True, rust=True)),
        ("scaffolder Compose reaches desktop policy tests", ["packages/create-kodera/assets/docker-compose.yml"],
         expect(web=True, rust=True)),
        ("unknown base runs all", None, dict.fromkeys(AREAS, True)),
        ("orchestrator runs all", [".github/workflows/ci.yml"], dict.fromkeys(AREAS, True)),
        ("plan runs all", ["scripts/ci/ci-plan.py"], dict.fromkeys(AREAS, True)),
        ("license checker runs all", ["scripts/ci/check-licenses.py"], dict.fromkeys(AREAS, True)),
        ("native bridge source runs Rust", ["packages/kodera-rs-ffi/src/lib.rs"],
         expect(rust=True)),
        ("native bridge workflow runs Rust", [".github/workflows/ci-native-crypto-bridge.yml"],
         expect(rust=True)),
        ("native bridge workflow lookalike runs none", [".github/workflows/ci-native-crypto-bridge-other.yml"],
         dict.fromkeys(AREAS, False)),
        ("native bridge lookalike does not run Rust", ["packages/kodera-rs-ffi-other/src/lib.rs"],
         expect()),
        ("Cargo advisory checker runs Rust", ["scripts/ci/check-cargo-advisories.py"],
         expect(rust=True)),
        ("Cargo advisory allowlist runs Rust", ["security/cargo-advisory-allowlist.json"],
         expect(rust=True)),
        ("EE tree runs server", ["ee/billing/api.py"],
         expect(server=True)),
        ("GLib backport-only change runs Rust", ["security/backports/glib-0.18.5/src/variant_iter.rs"],
         expect(rust=True)),
        ("new security backport runs Rust", ["security/backports/future-crate/verify.py"],
         expect(rust=True)),
        ("GLib qualifier-only change runs Rust", ["scripts/ci/qualify-glib-iterator.py"],
         expect(rust=True)),
        ("generated browser fixture reaches web and Rust", ["apps/web/tests/wasm/fixtures/host-adapter.mjs"],
         expect(web=True, rust=True)),
        ("generated build owner reaches Rust", ["scripts/ci/build-wasm-browser-proof.py"],
         expect(rust=True)),
        ("generated owner tests reach Rust", ["scripts/ci/build-wasm-browser-proof-selftest.py"],
         expect(rust=True)),
        ("real device store reaches the generated consumer", ["apps/web/src/features/confidential/local-state.ts"],
         expect(web=True, rust=True)),
        ("device HTTP record codec reaches the generated consumer", ["apps/web/src/features/confidential/device-http-record.ts"],
         expect(web=True, rust=True)),
        ("device CAS host reaches the generated consumer", ["apps/web/src/features/confidential/device-cas-host.ts"],
         expect(web=True, rust=True)),
        ("unrelated confidential spec does not run Rust", ["apps/web/src/features/confidential/device-http.spec.md"],
         expect(web=True)),
        ("shared Rust vectors reach web, Rust, iOS and Android", ["packages/kodera-rs/vectors/device-http-v1.json"],
         expect(web=True, rust=True, ios=True, android=True)),
        ("browser dependency lock reaches the generated consumer", ["package-lock.json"],
         expect(web=True, rust=True)),
        ("browser workspace metadata reaches the generated consumer", ["apps/web/package.json"],
         expect(web=True, rust=True)),
        ("lookalike fixture path does not run Rust", ["apps/web/tests/wasm-other/file.mjs"],
         expect(web=True)),
        ("docs only runs none", ["README.md", "docs/x.md"], dict.fromkeys(AREAS, False)),
        ("web only", ["apps/web/src/main.tsx"], expect(web=True)),
        ("web workflow triggers web only", [".github/workflows/ci-web.yml"], expect(web=True)),
        ("web E2E shard checker triggers web only", ["scripts/ci/check-web-e2e-shard-report.py"], expect(web=True)),
        ("server touches web (contract consumer)", ["apps/server/core/models.py"], expect(server=True, web=True)),
        ("rust core touches desktop, iOS and Android", ["packages/kodera-rs/src/lib.rs"],
         expect(rust=True, ios=True, android=True)),
        ("ios only does not trigger android", ["apps/ios/App/KoderaApp.swift"], expect(ios=True)),
        ("shared room-id fixture reaches ios and android", ["apps/ios/fixtures/matrix-room-ids.tsv"],
         expect(ios=True, android=True)),
        ("shared kvkb1 fixture reaches ios and android", ["apps/ios/fixtures/kvkb1-web-v1.tsv"],
         expect(ios=True, android=True)),
        ("unshared ios fixture stays ios only", ["apps/ios/fixtures/other.tsv"],
         expect(ios=True)),
        ("android only does not trigger ios", ["apps/android/app/src/main/AndroidManifest.xml"], expect(android=True)),
        ("ios workflow triggers ios only", [".github/workflows/ci-ios.yml"], expect(ios=True)),
        ("android workflow triggers android only", [".github/workflows/ci-android.yml"], expect(android=True)),
        ("play uploader reaches android only", ["scripts/release/upload-play-internal.py"], expect(android=True)),
        ("native token checker reaches ios and android", ["scripts/ci/check-native-tokens.py"],
         expect(ios=True, android=True)),
        ("tokens reach web, iOS and Android", ["packages/design-tokens/tokens.json"],
         expect(web=True, ios=True, android=True)),
        ("release workflow reaches rust, iOS and Android", [".github/workflows/release-binaries.yml"],
         expect(rust=True, ios=True, android=True)),
        ("a lookalike prefix does not match", ["apps/webhooks/x", "apps/serverless/y"], dict.fromkeys(AREAS, False)),
    ]
    # These changed paths include deletion-only changes: absent generated inputs
    # still require verification rather than making the qualification disappear.
    for path in [
        "security/backports/openmls_basic_credential-0.6.0/src/lib.rs",
        "security/backports/openmls_rust_crypto-0.6.0/src/lib.rs",
    ]:
        cases.append((f"native backport reaches Rust: {path}", [path], expect(rust=True)))
    for path in [
        "apps/web/src/features/confidential/native/kodera_rs_bg.wasm",
        "apps/web/src/features/confidential/native/snippets/kodera-rs-0123/inline0.js",
        "apps/web/native-generated/manifest.json",
        "apps/web/native-generated/provenance/result.json",
        "apps/web/scripts/check-native-generated.mjs",
        "apps/web/scripts/check-native-generated.selftest.mjs",
        "apps/web/src/features/confidential/device-http-record.ts",
        "apps/web/src/features/confidential/device-cas-host.ts",
        "apps/web/src/features/confidential/device-worker-protocol.ts",
        "apps/web/src/features/confidential/device-worker-client.ts",
        "apps/web/src/features/confidential/device.worker.ts",
        "apps/web/tests/worker-device/client.ts",
    ]:
        cases.append((f"checked native consumer reaches web and Rust: {path}", [path], expect(web=True, rust=True)))
    for path in [
        "apps/web/src/features/confidential/native-other/file.js",
        "apps/web/native-generated-other/manifest.json",
        "apps/web/scripts/check-native-generated-other.mjs",
        "apps/web/src/features/confidential/device.worker.ts.backup",
        "apps/web/tests/worker-device-other/client.ts",
    ]:
        cases.append((f"native consumer lookalike stays web only: {path}", [path], expect(web=True)))
    failures = [name for name, paths, want in cases if plan(paths) != want]
    if changed_paths("0" * 40, "HEAD") is not None:
        failures.append("an all-zero base must be unknown")
    if changed_paths("", "HEAD") is not None:
        failures.append("an empty base must be unknown")
    if changed_paths("deadbeef" * 5, "HEAD") is not None:
        failures.append("an unresolvable base must be unknown")
    if failures:
        sys.exit("ci-plan selftest FAILED: " + "; ".join(failures))
    print(f"OK: ci-plan selftest, {len(cases) + 3} cases")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--base", default="")
    parser.add_argument("--head", default="HEAD")
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args()
    if args.selftest:
        selftest()
        return
    for area, run in plan(changed_paths(args.base, args.head)).items():
        print(f"{area}={'true' if run else 'false'}")


if __name__ == "__main__":
    main()
