"""Dependency-free integrity check for the OpenMLS 0.6.0 provider backports."""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import shutil
import stat
import tempfile
import tomllib
from pathlib import Path

BACKPORTS_ROOT = Path(os.path.abspath(__file__)).parent
PROVENANCE_NAME = "openmls_provenance.json"
CRATES_IO_SOURCE = "registry+https://github.com/rust-lang/crates.io-index"
EXPECTED_PACKAGES: dict[str, tuple[str, str]] = {
    "openmls_basic_credential": ("0.6.0", "security/backports/openmls_basic_credential-0.6.0"),
    "openmls_rust_crypto": ("0.6.0", "security/backports/openmls_rust_crypto-0.6.0"),
}
ALLOWED_WORKSPACE_PATCHES = {
    "glib": {"path": "security/backports/glib-0.18.5"},
    "openmls_basic_credential": {"path": "security/backports/openmls_basic_credential-0.6.0"},
    "openmls_rust_crypto": {"path": "security/backports/openmls_rust_crypto-0.6.0"},
}
FORBIDDEN_LEGACY_PREFIXES = (
    ("crypto-bigint", "0.5."),
    ("elliptic-curve", "0.13."),
)


def sha(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def manifest_sha(files: dict[str, str]) -> str:
    return sha(json.dumps(files, sort_keys=True, separators=(",", ":")).encode())


def _dep_names(deps: list[str] | None) -> list[str]:
    return sorted(entry.split()[0] for entry in (deps or []))


def _ensure_no_symlink_ancestry(workspace: Path, relative_path: str) -> Path:
    rel = Path(relative_path)
    if rel.is_absolute() or ".." in rel.parts:
        raise ValueError(f"backport path escapes workspace: {relative_path}")
    current = workspace
    for part in rel.parts:
        current = current / part
        if current.is_symlink():
            raise ValueError(f"symlink in backport directory ancestry: {current}")
    resolved = current.resolve()
    workspace_resolved = workspace.resolve()
    if not resolved.is_relative_to(workspace_resolved):
        raise ValueError(f"backport path escapes workspace after resolve: {relative_path}")
    return current


def verify_source(workspace: Path, provenance_path: Path | None = None) -> None:
    backports = _ensure_no_symlink_ancestry(workspace, "security/backports")
    prov_file = provenance_path or (backports / PROVENANCE_NAME)
    if prov_file.is_symlink() or not prov_file.is_file():
        raise ValueError("missing or symlinked OpenMLS provenance manifest")
    provenance = json.loads(prov_file.read_text(encoding="utf-8"))
    if provenance.get("schema") != "openmls-backports-v1":
        raise ValueError("unexpected OpenMLS provenance schema")

    packages_meta = provenance.get("packages")
    if not isinstance(packages_meta, dict) or set(packages_meta) != set(EXPECTED_PACKAGES):
        raise ValueError("OpenMLS provenance must cover both canonical provider packages")

    cargo_toml_path = workspace / "Cargo.toml"
    cargo_lock_path = workspace / "Cargo.lock"
    if cargo_toml_path.is_symlink() or cargo_lock_path.is_symlink():
        raise ValueError("workspace Cargo.toml or Cargo.lock must not be a symlink")
    workspace_toml = tomllib.loads(cargo_toml_path.read_text(encoding="utf-8"))
    excludes = workspace_toml.get("workspace", {}).get("exclude", [])
    patch_tables = workspace_toml.get("patch", {})
    if not isinstance(patch_tables, dict) or set(patch_tables) != {"crates-io"}:
        raise ValueError("unexpected [patch] registry tables in workspace Cargo.toml")
    patches = patch_tables.get("crates-io", {})
    if patches != ALLOWED_WORKSPACE_PATCHES:
        raise ValueError("unexpected [patch.crates-io] overrides in workspace Cargo.toml")
    if "replace" in workspace_toml:
        raise ValueError("unexpected [replace] section in workspace Cargo.toml")

    lock = tomllib.loads(cargo_lock_path.read_text(encoding="utf-8"))
    lock_packages = lock.get("package", [])
    lock_by_name: dict[str, list[dict]] = {}
    for pkg in lock_packages:
        lock_by_name.setdefault(str(pkg.get("name", "")), []).append(pkg)

    for forbidden_name, forbidden_prefix in FORBIDDEN_LEGACY_PREFIXES:
        for pkg in lock_by_name.get(forbidden_name, []):
            if str(pkg.get("version", "")).startswith(forbidden_prefix):
                raise ValueError(
                    f"forbidden legacy crate version present in Cargo.lock: "
                    f"{forbidden_name} {pkg.get('version')}"
                )

    for pkg_name, (canonical_version, canonical_rel) in EXPECTED_PACKAGES.items():
        meta = packages_meta[pkg_name]
        if meta.get("version") != canonical_version or meta.get("relative_path") != canonical_rel:
            raise ValueError(f"canonical package identity or path mismatch for {pkg_name}")

        expected_files = meta["files"]
        expected_manifest_sha = meta["files_manifest_sha256"]
        expected_deps = sorted(meta["locked_dependency_names"])

        if manifest_sha(expected_files) != expected_manifest_sha:
            raise ValueError(f"provenance manifest digest mismatch for {pkg_name}")

        pkg_root = _ensure_no_symlink_ancestry(workspace, canonical_rel)
        if not pkg_root.is_dir():
            raise ValueError(f"missing backport directory: {canonical_rel}")

        actual_files: dict[str, str] = {}
        for path in pkg_root.rglob("*"):
            st = path.lstat()
            if stat.S_ISLNK(st.st_mode):
                raise ValueError(f"symlink inside backported package {pkg_name}: {path.name}")
            if stat.S_ISDIR(st.st_mode):
                continue
            if not stat.S_ISREG(st.st_mode):
                raise ValueError(f"non-regular file inside backported package {pkg_name}: {path.name}")
            rel = path.relative_to(pkg_root).as_posix()
            actual_files[rel] = sha(path.read_bytes())

        if set(actual_files) != set(expected_files):
            missing = sorted(set(expected_files) - set(actual_files))
            extra = sorted(set(actual_files) - set(expected_files))
            raise ValueError(
                f"backport file inventory mismatch for {pkg_name} "
                f"(missing={missing}, extra={extra})"
            )

        for rel, expected_digest in expected_files.items():
            if actual_files[rel] != expected_digest:
                raise ValueError(f"backported package file differs: {canonical_rel}/{rel}")

        cargo_meta = tomllib.loads((pkg_root / "Cargo.toml").read_text(encoding="utf-8"))
        pkg_section = cargo_meta.get("package", {})
        if pkg_section.get("name") != pkg_name or pkg_section.get("version") != canonical_version:
            raise ValueError(f"package identity changed for {pkg_name}")
        if pkg_section.get("license") != "MIT":
            raise ValueError(f"unexpected license for {pkg_name}: {pkg_section.get('license')}")

        if canonical_rel not in excludes or patches.get(pkg_name) != {"path": canonical_rel}:
            raise ValueError(f"workspace exclusion or [patch.crates-io] differs for {pkg_name}")

        locked = lock_by_name.get(pkg_name, [])
        if (
            len(locked) != 1
            or locked[0].get("version") != canonical_version
            or "source" in locked[0]
            or "checksum" in locked[0]
        ):
            raise ValueError(f"locked local source identity differs for {pkg_name}")

        actual_deps = _dep_names(locked[0].get("dependencies"))
        if actual_deps != expected_deps:
            raise ValueError(
                f"locked dependency name set differs for {pkg_name}: "
                f"expected={expected_deps} actual={actual_deps}"
            )

        # Verify every direct dependency of the provider resolves from crates.io with a checksum.
        for dep_spec in locked[0].get("dependencies", []):
            parts = dep_spec.split()
            dep_name = parts[0]
            dep_ver = parts[1] if len(parts) > 1 else None
            candidates = [
                p
                for p in lock_by_name.get(dep_name, [])
                if dep_ver is None or p.get("version") == dep_ver
            ]
            if not candidates:
                raise ValueError(f"unresolved provider dependency in Cargo.lock: {dep_spec}")
            for cand in candidates:
                if cand.get("source") != CRATES_IO_SOURCE or not cand.get("checksum"):
                    raise ValueError(
                        f"provider dependency not pinned to crates.io with checksum: {dep_name}"
                    )


def _replace_once(path: Path, old: str, new: str) -> None:
    text = path.read_text(encoding="utf-8")
    if old not in text:
        raise AssertionError(f"selftest setup failed: pattern not found in {path.name}")
    path.write_text(text.replace(old, new, 1), encoding="utf-8")


def _expect_refusal(label: str, expected_substr: str, fn) -> None:
    try:
        fn()
    except ValueError as exc:
        if expected_substr not in str(exc):
            raise AssertionError(
                f"selftest '{label}' failed with wrong error: expected {expected_substr!r}, got {str(exc)!r}"
            ) from exc
        return
    raise AssertionError(f"selftest failed: mutation '{label}' was unexpectedly admitted")


def run_selftest(workspace: Path) -> None:
    verify_source(workspace)

    def make_copy(tmp: Path) -> Path:
        copy = tmp / "repo"
        (copy / "security" / "backports").mkdir(parents=True)
        shutil.copy2(workspace / "Cargo.toml", copy / "Cargo.toml")
        shutil.copy2(workspace / "Cargo.lock", copy / "Cargo.lock")
        shutil.copy2(
            workspace / "security" / "backports" / PROVENANCE_NAME,
            copy / "security" / "backports" / PROVENANCE_NAME,
        )
        for sub in ("openmls_basic_credential-0.6.0", "openmls_rust_crypto-0.6.0"):
            shutil.copytree(
                workspace / "security" / "backports" / sub,
                copy / "security" / "backports" / sub,
            )
        return copy

    with tempfile.TemporaryDirectory(prefix="kodera-openmls-selftest-") as raw_tmp:
        tmp = Path(raw_tmp)

        # 1. Tampered source byte must fail.
        c1 = make_copy(tmp / "m1")
        target = c1 / "security" / "backports" / "openmls_rust_crypto-0.6.0" / "src" / "lib.rs"
        target.write_bytes(target.read_bytes() + b"\n// tamper\n")
        _expect_refusal("tampered-source-byte", "backported package file differs", lambda: verify_source(c1))

        # 2. Unexpected extra file must fail.
        c2 = make_copy(tmp / "m2")
        (c2 / "security" / "backports" / "openmls_basic_credential-0.6.0" / "EXTRA.txt").write_text(
            "unexpected\n", encoding="utf-8"
        )
        _expect_refusal("unexpected-extra-file", "backport file inventory mismatch", lambda: verify_source(c2))

        # 3. Deleted tracked file must fail.
        c3 = make_copy(tmp / "m3")
        (c3 / "security" / "backports" / "openmls_basic_credential-0.6.0" / "README.md").unlink()
        _expect_refusal("deleted-file", "backport file inventory mismatch", lambda: verify_source(c3))

        # 4. Symlink inside backport must fail.
        c4 = make_copy(tmp / "m4")
        (c4 / "security" / "backports" / "openmls_rust_crypto-0.6.0" / "evil-link").symlink_to(
            c4 / "Cargo.toml"
        )
        _expect_refusal("symlink-inside-backport", "symlink inside backported package", lambda: verify_source(c4))

        # 5. Altered [patch.crates-io] must fail.
        c5 = make_copy(tmp / "m5")
        _replace_once(
            c5 / "Cargo.toml",
            'openmls_rust_crypto = { path = "security/backports/openmls_rust_crypto-0.6.0" }',
            'openmls_rust_crypto = { path = "security/backports/other" }',
        )
        _expect_refusal("altered-patch-crates-io", "unexpected [patch.crates-io]", lambda: verify_source(c5))

        # 6. Registry source injected on backported package in Cargo.lock must fail.
        c6 = make_copy(tmp / "m6")
        _replace_once(
            c6 / "Cargo.lock",
            'name = "openmls_basic_credential"\nversion = "0.6.0"',
            'name = "openmls_basic_credential"\nversion = "0.6.0"\nsource = "registry+https://github.com/rust-lang/crates.io-index"',
        )
        _expect_refusal("registry-source-override", "locked local source identity differs", lambda: verify_source(c6))

        # 7. Reintroducing legacy crypto-bigint 0.5.5 in Cargo.lock must fail.
        c7 = make_copy(tmp / "m7")
        (c7 / "Cargo.lock").write_text(
            (c7 / "Cargo.lock").read_text(encoding="utf-8")
            + '\n[[package]]\nname = "crypto-bigint"\nversion = "0.5.5"\n',
            encoding="utf-8",
        )
        _expect_refusal("legacy-crypto-bigint-0.5", "forbidden legacy crate version", lambda: verify_source(c7))

        # 8. Reintroducing legacy elliptic-curve 0.13.8 in Cargo.lock must fail.
        c8 = make_copy(tmp / "m8")
        (c8 / "Cargo.lock").write_text(
            (c8 / "Cargo.lock").read_text(encoding="utf-8")
            + '\n[[package]]\nname = "elliptic-curve"\nversion = "0.13.8"\n',
            encoding="utf-8",
        )
        _expect_refusal("legacy-elliptic-curve-0.13", "forbidden legacy crate version", lambda: verify_source(c8))

        # 9. Symlinked backport directory ancestry must fail.
        c9 = make_copy(tmp / "m9")
        real_backports = tmp / "real-backports"
        shutil.move(str(c9 / "security" / "backports"), str(real_backports))
        (c9 / "security" / "backports").symlink_to(real_backports)
        _expect_refusal("symlink-ancestry", "symlink in backport directory ancestry", lambda: verify_source(c9))

        # 10. Direct provider dependency missing crates.io source/checksum must fail.
        c10 = make_copy(tmp / "m10")
        _replace_once(
            c10 / "Cargo.lock",
            'name = "openmls_traits"\nversion = "0.6.0"\nsource = "registry+https://github.com/rust-lang/crates.io-index"',
            'name = "openmls_traits"\nversion = "0.6.0"\nsource = "git+https://example.invalid/openmls"',
        )
        _expect_refusal(
            "non-crates-io-provider-dep",
            "provider dependency not pinned to crates.io with checksum",
            lambda: verify_source(c10),
        )


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Verify SHA-256 provenance and Cargo wiring of OpenMLS 0.6.0 backports."
    )
    parser.add_argument(
        "--selftest",
        action="store_true",
        help="Run negative mutation self-tests in temporary copies.",
    )
    parser.add_argument(
        "--workspace",
        type=Path,
        default=BACKPORTS_ROOT.parents[1],
        help="Repository root containing Cargo.toml and Cargo.lock.",
    )
    args = parser.parse_args()
    workspace = args.workspace.resolve()
    if args.selftest:
        run_selftest(workspace)
        print("OK: verify_openmls.py selftest passed (clean tree + 10 negative mutations refused).")
        return 0
    verify_source(workspace)
    print("OK: OpenMLS 0.6.0 backport sources, manifests, and Cargo.lock wiring verified.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
