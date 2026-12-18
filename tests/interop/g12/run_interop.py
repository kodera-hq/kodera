#!/usr/bin/env python3
"""G-12 3-Way Live Confidential Interop Harness (Web <-> iOS <-> Android).

Boots a real local Core HTTP server (`KODERA_E2EE_RELAY_ENABLED=true`) against a
disposable PostgreSQL database, builds `libkodera_rs_ffi.dylib` + UniFFI Swift/Kotlin
bindings strictly inside `$TMPDIR`, compiles ephemeral iOS (SwiftPM) and Android
(Gradle Kotlin/JVM) bindings-level drivers strictly inside `$TMPDIR`, and executes all
7 mandatory live scenarios (`S1`-`S7`) with zero mocks and zero `REL-10` leakage into
`apps/ios/` or `apps/android/`.
"""
# ruff: noqa: S603

from __future__ import annotations

import argparse
import contextlib
import json
import os
import re
import secrets
import select
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import time
from dataclasses import dataclass, field
from pathlib import Path
from typing import IO, Any, NoReturn
from uuid import uuid4

HERE = Path(__file__).resolve().parent
REPO_ROOT = HERE.parents[2]
SERVER_ROOT = REPO_ROOT / "apps" / "server"
IOS_PACKAGES = REPO_ROOT / "apps" / "ios" / "packages"
ANDROID_ROOT = REPO_ROOT / "apps" / "android"
FFI_TARGET_DEBUG = REPO_ROOT / "target" / "debug"
UNIFFI_CONFIG = REPO_ROOT / "packages" / "kodera-rs-ffi" / "uniffi.toml"

BASE_ENV_KEYS = ("PATH", "HOME", "TMPDIR", "LANG", "LC_ALL")
RPC_TIMEOUT_SECONDS = 60.0


def log(msg: str) -> None:
    print(msg, flush=True)


def require(cond: bool, msg: str) -> None:
    if not cond:
        raise AssertionError(msg)


def _handle_sigterm(signum: int, frame: object) -> NoReturn:
    del signum, frame
    raise SystemExit(1)


def minimal_env(extra: dict[str, str] | None = None) -> dict[str, str]:
    env = {k: os.environ[k] for k in BASE_ENV_KEYS if k in os.environ}
    if extra:
        env.update(extra)
    return env


def resolve_bin(name: str) -> str:
    resolved = shutil.which(name)
    if resolved is None:
        raise FileNotFoundError(f"Required executable not found on PATH: {name}")
    return resolved


def free_loopback_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return int(sock.getsockname()[1])


def _worktree_roots() -> list[Path]:
    git_bin = shutil.which("git")
    if git_bin is None:
        return []
    probe = subprocess.run(
        [git_bin, "worktree", "list", "--porcelain"],
        cwd=REPO_ROOT,
        capture_output=True,
        text=True,
        check=False,
    )
    if probe.returncode != 0:
        return []
    roots: list[Path] = []
    for line in probe.stdout.splitlines():
        if line.startswith("worktree "):
            roots.append(Path(line.removeprefix("worktree ").strip()))
    return roots


def find_server_python() -> list[str]:
    override = os.environ.get("KODERA_SERVER_PYTHON")
    if override and Path(override).is_file():
        return [override]
    local_venv = SERVER_ROOT / ".venv" / "bin" / "python"
    if local_venv.is_file():
        return [str(local_venv)]
    for wt_root in _worktree_roots():
        candidate = wt_root / "apps" / "server" / ".venv" / "bin" / "python"
        if candidate.is_file():
            return [str(candidate)]
    if shutil.which("uv"):
        return ["uv", "run", "--project", str(SERVER_ROOT), "python"]
    return [sys.executable]


def pick_postgres_image() -> str:
    override = os.environ.get("KODERA_G12_PG_IMAGE")
    if override:
        return override
    res = subprocess.run(
        [resolve_bin("docker"), "images", "--format", "{{.Repository}}:{{.Tag}}"],
        check=True,
        capture_output=True,
        text=True,
    )
    images = [line.strip() for line in res.stdout.splitlines() if line.strip()]
    for preferred in (
        "postgres:16-alpine",
        "postgres:16",
        "postgres:18.7-alpine",
        "postgres:18-alpine",
    ):
        if preferred in images:
            return preferred
    for img in images:
        if img.startswith("postgres:") and not img.endswith("<none>"):
            return img
    return "postgres:16-alpine"


class DisposablePostgres:
    def __init__(self) -> None:
        self.container_name: str | None = None
        self.database_url: str = ""

    def start(self) -> str:
        external = os.environ.get("KODERA_G12_DATABASE_URL")
        if external:
            self.database_url = external
            return external

        image = pick_postgres_image()
        port = free_loopback_port()
        password = secrets.token_hex(16)
        db_name = "kodera_server"
        name = f"kodera-g12-pg-{uuid4().hex[:10]}"
        self.container_name = name

        docker_bin = resolve_bin("docker")
        subprocess.run(
            [
                docker_bin,
                "run",
                "--rm",
                "-d",
                "--name",
                name,
                "-e",
                f"POSTGRES_PASSWORD={password}",
                "-e",
                f"POSTGRES_DB={db_name}",
                "-e",
                "POSTGRES_USER=kodera",
                "-p",
                f"127.0.0.1:{port}:5432",
                image,
            ],
            check=True,
            capture_output=True,
            text=True,
        )

        deadline = time.monotonic() + 60.0
        while time.monotonic() < deadline:
            # Probe TCP 127.0.0.1:5432 explicitly (avoids Unix-socket init race).
            probe = subprocess.run(
                [
                    docker_bin,
                    "exec",
                    name,
                    "pg_isready",
                    "-h",
                    "127.0.0.1",
                    "-p",
                    "5432",
                    "-U",
                    "kodera",
                    "-d",
                    db_name,
                ],
                capture_output=True,
                text=True,
                check=False,
            )
            if probe.returncode == 0:
                self.database_url = f"postgresql://kodera:{password}@127.0.0.1:{port}/{db_name}"
                return self.database_url
            time.sleep(0.25)
        raise RuntimeError(f"Disposable PostgreSQL container {name} did not become ready in time")

    def stop(self) -> None:
        if self.container_name:
            subprocess.run(
                [resolve_bin("docker"), "rm", "-f", "-v", self.container_name],
                capture_output=True,
                text=True,
                check=False,
            )
            self.container_name = None


class CoreServerProcess:
    def __init__(self, tmp_dir: Path, database_url: str) -> None:
        self.tmp_dir = tmp_dir
        self.database_url = database_url
        self.port = free_loopback_port()
        self.ready_file = tmp_dir / "core_ready.json"
        self.log_file = tmp_dir / "core_server.log"
        self._log_handle: IO[str] | None = None
        self.proc: subprocess.Popen[str] | None = None
        self.metadata: dict[str, Any] = {}

    def start(self) -> dict[str, Any]:
        py_cmd = find_server_python()
        cmd = [
            *py_cmd,
            str(HERE / "core_server.py"),
            "--server-root",
            str(SERVER_ROOT),
            "--port",
            str(self.port),
            "--ready-file",
            str(self.ready_file),
        ]
        self._log_handle = self.log_file.open("w", encoding="utf-8")
        # Pass DATABASE_URL via environment only (never CLI argv).
        clean_env = minimal_env({"DATABASE_URL": self.database_url})
        self.proc = subprocess.Popen(
            cmd,
            stdout=self._log_handle,
            stderr=subprocess.STDOUT,
            text=True,
            env=clean_env,
        )
        deadline = time.monotonic() + 90.0
        while time.monotonic() < deadline:
            if self.ready_file.is_file():
                self.metadata = json.loads(self.ready_file.read_text(encoding="utf-8"))
                return self.metadata
            if self.proc.poll() is not None:
                output = self.log_file.read_text(encoding="utf-8")
                raise RuntimeError(
                    f"Core server exited prematurely ({self.proc.returncode}):\n{output}"
                )
            time.sleep(0.2)
        output = self.log_file.read_text(encoding="utf-8")
        raise RuntimeError(f"Core server timed out waiting for readiness:\n{output}")

    def stop(self) -> None:
        try:
            if self.proc is not None:
                if self.proc.poll() is None:
                    self.proc.terminate()
                    try:
                        self.proc.wait(timeout=10)
                    except subprocess.TimeoutExpired:
                        self.proc.kill()
                        self.proc.wait(timeout=5)
                self.proc = None
        finally:
            if self._log_handle is not None:
                self._log_handle.close()
                self._log_handle = None


class DriverClient:
    """Line-delimited JSON-RPC driver with file-backed stderr drain & strict RPC timeout."""

    def __init__(
        self,
        name: str,
        cmd: list[str],
        logs_dir: Path,
        env_extra: dict[str, str] | None = None,
    ) -> None:
        self.name = name
        self.cmd = cmd
        logs_dir.mkdir(parents=True, exist_ok=True)
        self.stderr_path = logs_dir / f"{name}-{uuid4().hex[:6]}.stderr.log"
        self._stderr_handle: IO[str] | None = self.stderr_path.open("w", encoding="utf-8")
        self._stdout_buf = bytearray()
        self.proc: subprocess.Popen[bytes] = subprocess.Popen(
            cmd,
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=self._stderr_handle,
            bufsize=0,
            env=minimal_env(env_extra),
        )

    @property
    def pid(self) -> int:
        return self.proc.pid

    def _stderr_tail(self) -> str:
        if not self.stderr_path.is_file():
            return ""
        text = self.stderr_path.read_text(encoding="utf-8", errors="replace")
        return text[-4000:]

    def _read_line_with_timeout(self, *, op: str, timeout_s: float) -> str:
        assert self.proc.stdout is not None
        fd = self.proc.stdout.fileno()
        deadline = time.monotonic() + timeout_s
        while True:
            newline_idx = self._stdout_buf.find(b"\n")
            if newline_idx != -1:
                raw = bytes(self._stdout_buf[:newline_idx])
                del self._stdout_buf[: newline_idx + 1]
                return raw.decode("utf-8")
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                self.force_close()
                raise TimeoutError(
                    f"[{self.name}] timed out after {timeout_s:.1f}s waiting for op={op}:\n"
                    f"{self._stderr_tail()}"
                )
            ready, _, _ = select.select([fd], [], [], remaining)
            if not ready:
                self.force_close()
                raise TimeoutError(
                    f"[{self.name}] timed out after {timeout_s:.1f}s waiting for op={op}:\n"
                    f"{self._stderr_tail()}"
                )
            chunk = os.read(fd, 4096)
            if not chunk:
                if self._stdout_buf:
                    raw = bytes(self._stdout_buf)
                    self._stdout_buf.clear()
                    return raw.decode("utf-8")
                raise RuntimeError(
                    f"[{self.name}] EOF waiting for op={op} (rc={self.proc.poll()}):\n"
                    f"{self._stderr_tail()}"
                )
            self._stdout_buf.extend(chunk)

    def call(
        self,
        op: str,
        *,
        timeout_s: float = RPC_TIMEOUT_SECONDS,
        **kwargs: Any,
    ) -> dict[str, Any]:
        if self.proc.poll() is not None:
            raise RuntimeError(
                f"[{self.name}] process died before op={op} (rc={self.proc.returncode}):\n"
                f"{self._stderr_tail()}"
            )
        payload = {"op": op, **kwargs}
        assert self.proc.stdin is not None
        self.proc.stdin.write((json.dumps(payload) + "\n").encode("utf-8"))
        self.proc.stdin.flush()

        line = self._read_line_with_timeout(op=op, timeout_s=timeout_s)
        resp: dict[str, Any] = json.loads(line)
        if not resp.get("ok"):
            raise RuntimeError(f"[{self.name}] op={op} failed: {resp.get('error')}")
        return resp

    def shutdown_and_wait(self) -> int:
        try:
            if self.proc.poll() is None:
                try:
                    self.call("shutdown", timeout_s=10.0)
                except (OSError, RuntimeError, TimeoutError):
                    self.proc.terminate()
                try:
                    return self.proc.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    self.proc.kill()
                    return self.proc.wait(timeout=5)
            return self.proc.returncode or 0
        finally:
            self._close_stderr()

    def force_close(self) -> None:
        try:
            if self.proc.poll() is None:
                self.proc.terminate()
                try:
                    self.proc.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    self.proc.kill()
                    self.proc.wait(timeout=5)
        finally:
            self._close_stderr()

    def _close_stderr(self) -> None:
        if self._stderr_handle is not None:
            self._stderr_handle.close()
            self._stderr_handle = None


def build_rust_ffi_and_bindings(bindgen_dir: Path) -> Path:
    log("[setup] Building libkodera_rs_ffi.dylib and kodera-ffi-bindgen...")
    cargo_bin = resolve_bin("cargo")
    subprocess.run(
        [cargo_bin, "build", "--locked", "--offline", "-p", "kodera-rs-ffi", "--lib"],
        cwd=REPO_ROOT,
        check=True,
    )
    subprocess.run(
        [
            cargo_bin,
            "build",
            "--locked",
            "--offline",
            "-p",
            "kodera-rs-ffi",
            "--features",
            "bindgen",
            "--bin",
            "kodera-ffi-bindgen",
        ],
        cwd=REPO_ROOT,
        check=True,
    )
    dylib = FFI_TARGET_DEBUG / "libkodera_rs_ffi.dylib"
    require(dylib.is_file(), f"Missing built dylib at {dylib}")
    bindgen_bin = FFI_TARGET_DEBUG / "kodera-ffi-bindgen"
    bindgen_dir.mkdir(parents=True, exist_ok=True)
    # Generate Swift bindings using the repo's uniffi.toml verbatim.
    subprocess.run(
        [
            str(bindgen_bin),
            "generate",
            "--library",
            str(dylib),
            "--language",
            "swift",
            "--config",
            str(UNIFFI_CONFIG),
            "--out-dir",
            str(bindgen_dir),
            "--no-format",
        ],
        cwd=REPO_ROOT,
        check=True,
    )
    # For host-JVM execution on macOS, derive an ephemeral uniffi config with android=false
    # (standard java.lang.ref.Cleaner instead of android.os.Build) while preserving all renames.
    jvm_uniffi_cfg = bindgen_dir / "uniffi-jvm.toml"
    jvm_cfg_text = UNIFFI_CONFIG.read_text(encoding="utf-8").replace(
        "android = true", "android = false"
    )
    require("android = false" in jvm_cfg_text, "failed to derive android = false JVM uniffi config")
    jvm_uniffi_cfg.write_text(jvm_cfg_text, encoding="utf-8")
    subprocess.run(
        [
            str(bindgen_bin),
            "generate",
            "--library",
            str(dylib),
            "--language",
            "kotlin",
            "--config",
            str(jvm_uniffi_cfg),
            "--out-dir",
            str(bindgen_dir),
            "--no-format",
        ],
        cwd=REPO_ROOT,
        check=True,
    )
    return dylib


def build_ios_driver(tmp_dir: Path, bindgen_dir: Path) -> Path:
    log("[setup] Building ephemeral iOS SwiftPM driver in $TMPDIR...")
    pkg_dir = tmp_dir / "ios-driver"
    scratch_dir = tmp_dir / "ios-scratch"
    c_inc = pkg_dir / "Sources" / "KoderaCryptoFFI" / "include"
    swift_ffi = pkg_dir / "Sources" / "KoderaCrypto"
    driver_src = pkg_dir / "Sources" / "G12IosDriver"
    c_inc.mkdir(parents=True, exist_ok=True)
    swift_ffi.mkdir(parents=True, exist_ok=True)
    driver_src.mkdir(parents=True, exist_ok=True)

    shutil.copy2(bindgen_dir / "KoderaCryptoFFI.h", c_inc / "KoderaCryptoFFI.h")
    shutil.copy2(bindgen_dir / "KoderaCryptoFFI.modulemap", c_inc / "module.modulemap")
    (pkg_dir / "Sources" / "KoderaCryptoFFI" / "shim.c").write_text(
        "void g12_ffi_shim(void) {}\n", encoding="utf-8"
    )
    shutil.copy2(bindgen_dir / "KoderaCrypto.swift", swift_ffi / "KoderaCrypto.swift")
    shutil.copy2(HERE / "drivers" / "ios" / "main.swift", driver_src / "main.swift")

    domain_path = str((IOS_PACKAGES / "KoderaDomain").resolve())
    client_path = str((IOS_PACKAGES / "KoderaClient").resolve())
    lib_dir = str(FFI_TARGET_DEBUG.resolve())

    package_swift = f"""// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "G12IosDriver",
    platforms: [.macOS(.v13)],
    dependencies: [
        .package(path: "{domain_path}"),
        .package(path: "{client_path}"),
    ],
    targets: [
        .target(
            name: "KoderaCryptoFFI",
            publicHeadersPath: "include"
        ),
        .target(
            name: "KoderaCrypto",
            dependencies: ["KoderaCryptoFFI"],
            swiftSettings: [.swiftLanguageMode(.v5)]
        ),
        .executableTarget(
            name: "G12IosDriver",
            dependencies: [
                .product(name: "KoderaDomain", package: "KoderaDomain"),
                .product(name: "KoderaClient", package: "KoderaClient"),
                "KoderaCrypto",
            ],
            linkerSettings: [
                .unsafeFlags([
                    "-L{lib_dir}",
                    "-lkodera_rs_ffi",
                    "-Xlinker", "-rpath", "-Xlinker", "{lib_dir}",
                ])
            ]
        ),
    ]
)
"""
    (pkg_dir / "Package.swift").write_text(package_swift, encoding="utf-8")
    swift_bin = resolve_bin("swift")
    subprocess.run(
        [
            swift_bin,
            "build",
            "--package-path",
            str(pkg_dir),
            "--scratch-path",
            str(scratch_dir),
            "--product",
            "G12IosDriver",
        ],
        check=True,
    )
    bin_dir = subprocess.run(
        [
            swift_bin,
            "build",
            "--package-path",
            str(pkg_dir),
            "--scratch-path",
            str(scratch_dir),
            "--show-bin-path",
        ],
        check=True,
        capture_output=True,
        text=True,
    ).stdout.strip()
    bin_path = Path(bin_dir) / "G12IosDriver"
    require(bin_path.is_file(), f"Missing built iOS driver binary at {bin_path}")
    return bin_path


def build_android_driver(tmp_dir: Path, bindgen_dir: Path) -> Path:
    log(
        "[setup] Building :domain:jar :client:jar and ephemeral Android Kotlin/JVM driver in $TMPDIR..."
    )
    gradlew = ANDROID_ROOT / "gradlew"

    # Redirect :domain and :client build outputs into $TMPDIR so apps/android/ is never mutated
    # and any pre-existing developer build/ directories are never touched or deleted.
    mod_build_root = tmp_dir / "android-mod-build"
    mod_build_root.mkdir(parents=True, exist_ok=True)
    init_script = tmp_dir / "redirect-build.init.gradle.kts"
    init_script.write_text(
        f"""allprojects {{
    if (name == "domain" || name == "client") {{
        layout.buildDirectory.set(file("{mod_build_root.resolve()}/$name"))
    }}
}}
""",
        encoding="utf-8",
    )
    subprocess.run(
        [
            str(gradlew),
            "--no-daemon",
            "--init-script",
            str(init_script),
            ":domain:jar",
            ":client:jar",
        ],
        cwd=ANDROID_ROOT,
        check=True,
    )
    domain_jar = mod_build_root / "domain" / "libs" / "domain.jar"
    client_jar = mod_build_root / "client" / "libs" / "client.jar"
    require(domain_jar.is_file(), f"Missing {domain_jar}")
    require(client_jar.is_file(), f"Missing {client_jar}")

    proj_dir = tmp_dir / "android-driver"
    libs_dir = proj_dir / "libs"
    src_crypto = proj_dir / "src" / "main" / "kotlin" / "io" / "kodera" / "crypto"
    src_driver = proj_dir / "src" / "main" / "kotlin" / "io" / "kodera" / "g12" / "android"
    libs_dir.mkdir(parents=True, exist_ok=True)
    src_crypto.mkdir(parents=True, exist_ok=True)
    src_driver.mkdir(parents=True, exist_ok=True)

    shutil.copy2(domain_jar, libs_dir / "domain.jar")
    shutil.copy2(client_jar, libs_dir / "client.jar")
    shutil.copy2(
        bindgen_dir / "io" / "kodera" / "crypto" / "kodera_crypto.kt",
        src_crypto / "kodera_crypto.kt",
    )
    shutil.copy2(HERE / "drivers" / "android" / "Main.kt", src_driver / "Main.kt")

    (proj_dir / "settings.gradle.kts").write_text(
        """pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
        google()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
        google()
    }
}
rootProject.name = "g12-android-driver"
""",
        encoding="utf-8",
    )

    (proj_dir / "build.gradle.kts").write_text(
        """import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.jvm") version "2.4.21"
    application
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(files("libs/domain.jar", "libs/client.jar"))
    implementation("net.java.dev.jna:jna:5.19.1")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("com.google.code.gson:gson:2.15.0")
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
}

application {
    mainClass.set("io.kodera.g12.android.MainKt")
}
""",
        encoding="utf-8",
    )

    subprocess.run(
        [str(gradlew), "--no-daemon", "-p", str(proj_dir), "installDist"],
        cwd=ANDROID_ROOT,
        check=True,
    )
    launcher = proj_dir / "build" / "install" / "g12-android-driver" / "bin" / "g12-android-driver"
    require(launcher.is_file(), f"Missing built Android driver launcher at {launcher}")
    return launcher


def assert_security_code(code: Any, label: str) -> list[str]:
    require(
        isinstance(code, list)
        and len(code) == 8
        and all(isinstance(g, str) and re.fullmatch(r"[0-9]{4}", g) is not None for g in code),
        f"{label}: invalid 8x4 security code",
    )
    return list(code)


@dataclass
class ScenarioResult:
    id: str
    name: str
    status: str
    duration_s: float
    details: dict[str, Any] = field(default_factory=dict)


def run_all_scenarios(report_json_path: Path | None) -> dict[str, Any]:
    results: list[ScenarioResult] = []
    pg = DisposablePostgres()
    core: CoreServerProcess | None = None
    web: DriverClient | None = None
    web_backup2: DriverClient | None = None
    ios: DriverClient | None = None
    android: DriverClient | None = None
    t_total = time.monotonic()

    with tempfile.TemporaryDirectory(prefix="kodera-g12-") as tmp_str:
        tmp_dir = Path(tmp_str)
        logs_dir = tmp_dir / "logs"
        try:
            bindgen_dir = tmp_dir / "bindgen"
            build_rust_ffi_and_bindings(bindgen_dir)
            ios_bin = build_ios_driver(tmp_dir, bindgen_dir)
            android_bin = build_android_driver(tmp_dir, bindgen_dir)

            log("[setup] Starting disposable PostgreSQL and live Core HTTP server...")
            db_url = pg.start()
            core = CoreServerProcess(tmp_dir, db_url)
            meta = core.start()
            origin = meta["origin"]
            org_id = meta["organisationId"]
            channel_id = meta["channelId"]
            alice_m = meta["members"]["alice"]
            bob_m = meta["members"]["bob"]
            carol_m = meta["members"]["carol"]
            log(f"[setup] Core live at {origin} (org={org_id}, channel={channel_id})")

            web_vault = tmp_dir / "vault_web"
            web_vault_2 = tmp_dir / "vault_web_2"
            ios_vault = tmp_dir / "vault_ios"
            android_vault = tmp_dir / "vault_android"

            web_cmd = [
                resolve_bin("node"),
                "--experimental-transform-types",
                str(HERE / "drivers" / "web" / "driver.mjs"),
            ]
            ios_env = {
                "KODERA_E2EE_RELAY_ENABLED": "true",
                "DYLD_LIBRARY_PATH": str(FFI_TARGET_DEBUG.resolve()),
            }
            android_env = {
                "JAVA_OPTS": f"-Djna.library.path={FFI_TARGET_DEBUG.resolve()}",
            }

            web = DriverClient("web", web_cmd, logs_dir)
            ios = DriverClient("ios", [str(ios_bin)], logs_dir, env_extra=ios_env)
            android = DriverClient("android", [str(android_bin)], logs_dir, env_extra=android_env)

            # ------------------------------------------------------------------
            # S1 — Device Registration & Verification Bundles
            # ------------------------------------------------------------------
            t0 = time.monotonic()
            log(
                "[S1] Registering devices, publishing KeyPackages & verification bundles "
                "(Web, iOS, Android)..."
            )
            alice = web.call(
                "init_device",
                origin=origin,
                organisationId=org_id,
                accountId=alice_m["userId"],
                membershipId=alice_m["membershipId"],
                bearerToken=alice_m["bearerToken"],
                vaultDir=str(web_vault),
                displayName="Alice Web",
            )
            bob = ios.call(
                "init_device",
                origin=origin,
                organisationId=org_id,
                accountId=bob_m["userId"],
                membershipId=bob_m["membershipId"],
                bearerToken=bob_m["bearerToken"],
                vaultDir=str(ios_vault),
                displayName="Bob iOS",
            )
            carol = android.call(
                "init_device",
                origin=origin,
                organisationId=org_id,
                accountId=carol_m["userId"],
                membershipId=carol_m["membershipId"],
                bearerToken=carol_m["bearerToken"],
                vaultDir=str(android_vault),
                displayName="Carol Android",
            )
            alice_code = assert_security_code(alice["securityCode"], "Alice S1 code")
            bob_code = assert_security_code(bob["securityCode"], "Bob S1 code")
            carol_code = assert_security_code(carol["securityCode"], "Carol S1 code")
            require(
                len({alice["deviceId"], bob["deviceId"], carol["deviceId"]}) == 3,
                "duplicate deviceIds",
            )
            s1_time = time.monotonic() - t0
            log(
                f"[S1] Devices admitted: Alice={alice['deviceId'][:8]}.. "
                f"Bob={bob['deviceId'][:8]}.. Carol={carol['deviceId'][:8]}.. ({s1_time:.2f}s)"
            )

            # ------------------------------------------------------------------
            # S2 — Room Creation & 3-Way Admission (+ S1 3x3 Security Code Parity)
            # ------------------------------------------------------------------
            t0 = time.monotonic()
            log(
                "[S2] Creating confidential room on Web (epoch 0), "
                "admitting iOS (epoch 1) & Android (epoch 2)..."
            )
            room_created = web.call("create_room", channelId=channel_id)
            room_id = room_created["roomId"]
            require(room_created["epoch"] == 0, f"expected epoch 0, got {room_created}")

            roster_e1 = [
                {"deviceId": alice["deviceId"], "publicKeyHex": alice["publicKeyHex"]},
                {"deviceId": bob["deviceId"], "publicKeyHex": bob["publicKeyHex"]},
            ]
            add_bob = web.call(
                "admit_member",
                roomId=room_id,
                targetDeviceId=bob["deviceId"],
                currentRoster=roster_e1,
            )
            require(add_bob["epoch"] == 1, f"expected epoch 1 after Bob add, got {add_bob}")

            roster_e2 = [
                {"deviceId": alice["deviceId"], "publicKeyHex": alice["publicKeyHex"]},
                {"deviceId": bob["deviceId"], "publicKeyHex": bob["publicKeyHex"]},
                {"deviceId": carol["deviceId"], "publicKeyHex": carol["publicKeyHex"]},
            ]
            add_carol = web.call(
                "admit_member",
                roomId=room_id,
                targetDeviceId=carol["deviceId"],
                currentRoster=roster_e2,
            )
            require(add_carol["epoch"] == 2, f"expected epoch 2 after Carol add, got {add_carol}")

            bob_joined = ios.call("join_room", roomId=room_id, roster=roster_e2)
            require(bob_joined["epoch"] == 2, f"Bob iOS expected epoch 2, got {bob_joined}")

            carol_joined = android.call("join_room", roomId=room_id, roster=roster_e2)
            require(
                carol_joined["epoch"] == 2, f"Carol Android expected epoch 2, got {carol_joined}"
            )

            # Verify 3x3 live discoverRoom via real Web, iOS, and Android client verification logic!
            expected_codes = {
                alice["deviceId"]: alice_code,
                bob["deviceId"]: bob_code,
                carol["deviceId"]: carol_code,
            }
            for platform_name, driver in (("web", web), ("ios", ios), ("android", android)):
                disc = driver.call("discover_room", roomId=room_id)
                require(disc["epoch"] == 2, f"{platform_name} discovery epoch != 2: {disc}")
                require(disc["rekeyRequired"] is False, f"{platform_name} unexpected rekeyRequired")
                require(
                    set(disc["deviceIds"]) == set(expected_codes.keys()),
                    f"{platform_name} deviceIds mismatch",
                )
                for dev_id, expected_code in expected_codes.items():
                    entry = disc["devices"][dev_id]
                    require(
                        entry["state"] == "signed",
                        f"{platform_name} saw device {dev_id} as {entry['state']} (expected signed)",
                    )
                    require(
                        entry["securityCode"] == expected_code,
                        f"{platform_name} 8x4 code mismatch for {dev_id}: "
                        f"{entry['securityCode']} != {expected_code}",
                    )

            s2_time = time.monotonic() - t0
            results.append(
                ScenarioResult(
                    id="S1",
                    name="Device Registration, KeyPackages & 3x3 8x4 Security Code Parity",
                    status="PASS",
                    duration_s=round(s1_time, 3),
                    details={
                        "aliceDeviceId": alice["deviceId"],
                        "bobDeviceId": bob["deviceId"],
                        "carolDeviceId": carol["deviceId"],
                        "verifiedPairs": 9,
                        "aliceCode": " ".join(alice_code),
                        "bobCode": " ".join(bob_code),
                        "carolCode": " ".join(carol_code),
                    },
                )
            )
            results.append(
                ScenarioResult(
                    id="S2",
                    name="Room Creation & 3-Way Admission (Epoch 0 -> 1 -> 2)",
                    status="PASS",
                    duration_s=round(s2_time, 3),
                    details={
                        "roomId": room_id,
                        "epoch": 2,
                        "bobCommitsCaughtUp": bob_joined["commitsApplied"],
                    },
                )
            )
            log(
                f"[S2] PASS: All 3 platforms joined room {room_id[:8]}.. at epoch 2 & "
                f"matched 9/9 8x4 codes ({s2_time:.2f}s)"
            )

            # ------------------------------------------------------------------
            # S3 — Cross-Platform Send & Decrypt (All 6 Directions)
            # ------------------------------------------------------------------
            t0 = time.monotonic()
            log("[S3] Exchanging encrypted UTF-8/emoji messages across all 6 directions...")
            msg_web = "Bonjour depuis Web — été café 🔐🚀"
            msg_ios = "Salut depuis iOS — château Noël 🍎✨"
            msg_android = "Coucou depuis Android — garçon cœur 🤖🌍"

            s_web = web.call("send_message", roomId=room_id, text=msg_web)
            s_ios = ios.call("send_message", roomId=room_id, text=msg_ios)
            s_and = android.call("send_message", roomId=room_id, text=msg_android)
            require(
                s_web["epoch"] == 2 and s_ios["epoch"] == 2 and s_and["epoch"] == 2,
                f"S3 epoch mismatch: {s_web}, {s_ios}, {s_and}",
            )

            web_sync = web.call("sync", roomId=room_id, roster=roster_e2)
            ios_sync = ios.call("sync", roomId=room_id, roster=roster_e2)
            and_sync = android.call("sync", roomId=room_id, roster=roster_e2)

            def assert_received(
                sync_res: dict[str, Any],
                receiver: str,
                expected_list: list[tuple[str, int, str]],
            ) -> None:
                got = [
                    (m["senderDeviceId"], m["sequence"], m["text"]) for m in sync_res["messages"]
                ]
                require(
                    got == expected_list,
                    f"[S3] {receiver} received mismatch:\n  got:      {got}\n  expected: {expected_list}",
                )
                for m in sync_res["messages"]:
                    require(m["epoch"] == 2, f"[S3] {receiver} message epoch != 2: {m}")

            assert_received(
                web_sync,
                "web",
                [
                    (bob["deviceId"], s_ios["sequence"], msg_ios),
                    (carol["deviceId"], s_and["sequence"], msg_android),
                ],
            )
            assert_received(
                ios_sync,
                "ios",
                [
                    (alice["deviceId"], s_web["sequence"], msg_web),
                    (carol["deviceId"], s_and["sequence"], msg_android),
                ],
            )
            assert_received(
                and_sync,
                "android",
                [
                    (alice["deviceId"], s_web["sequence"], msg_web),
                    (bob["deviceId"], s_ios["sequence"], msg_ios),
                ],
            )

            s3_time = time.monotonic() - t0
            results.append(
                ScenarioResult(
                    id="S3",
                    name="Cross-Platform Send & Decrypt (All 6 Directions, UTF-8 + Emoji)",
                    status="PASS",
                    duration_s=round(s3_time, 3),
                    details={
                        "directionsVerified": 6,
                        "sequences": [s_web["sequence"], s_ios["sequence"], s_and["sequence"]],
                    },
                )
            )
            log(f"[S3] PASS: All 6 cross-platform directions verified byte-exact ({s3_time:.2f}s)")

            # ------------------------------------------------------------------
            # S4 — Cold Restart (Kill & Relaunch Fresh iOS + Android Processes)
            # ------------------------------------------------------------------
            t0 = time.monotonic()
            log(
                "[S4] Terminating iOS and Android driver processes and relaunching cold "
                "from disk vaults..."
            )
            old_ios_pid = ios.pid
            old_and_pid = android.pid
            ios_rc = ios.shutdown_and_wait()
            and_rc = android.shutdown_and_wait()
            require(
                ios_rc == 0 and and_rc == 0,
                f"clean shutdown failed: ios={ios_rc}, android={and_rc}",
            )

            ios = DriverClient("ios-restarted", [str(ios_bin)], logs_dir, env_extra=ios_env)
            android = DriverClient(
                "android-restarted", [str(android_bin)], logs_dir, env_extra=android_env
            )
            require(ios.pid != old_ios_pid and android.pid != old_and_pid, "expected fresh OS PIDs")

            ios_restored = ios.call(
                "cold_restore",
                origin=origin,
                bearerToken=bob_m["bearerToken"],
                vaultDir=str(ios_vault),
                roomId=room_id,
                roster=roster_e2,
            )
            and_restored = android.call(
                "cold_restore",
                origin=origin,
                bearerToken=carol_m["bearerToken"],
                vaultDir=str(android_vault),
                roomId=room_id,
                roster=roster_e2,
            )
            require(
                ios_restored["epoch"] == 2 and ios_restored["historyCount"] == 3,
                f"iOS cold restore mismatch: {ios_restored}",
            )
            require(
                and_restored["epoch"] == 2 and and_restored["historyCount"] == 3,
                f"Android cold restore mismatch: {and_restored}",
            )
            require(
                ios_restored["historyTexts"] == [msg_web, msg_ios, msg_android],
                f"iOS history mismatch: {ios_restored['historyTexts']}",
            )
            require(
                and_restored["historyTexts"] == [msg_web, msg_ios, msg_android],
                f"Android history mismatch: {and_restored['historyTexts']}",
            )
            require(ios_restored["securityCode"] == bob_code, "iOS code drifted after cold restart")
            require(
                and_restored["securityCode"] == carol_code,
                "Android code drifted after cold restart",
            )

            msg_post_ios = "Post-restart depuis iOS — continuité parfaite 🔄"
            msg_post_and = "Post-restart depuis Android — zéro perte 🔋"
            msg_post_web = "Post-restart depuis Web — 3-way OK 🌐"

            p_ios = ios.call("send_message", roomId=room_id, text=msg_post_ios)
            p_and = android.call("send_message", roomId=room_id, text=msg_post_and)
            p_web = web.call("send_message", roomId=room_id, text=msg_post_web)

            web_post = web.call("sync", roomId=room_id, roster=roster_e2)
            ios_post = ios.call("sync", roomId=room_id, roster=roster_e2)
            and_post = android.call("sync", roomId=room_id, roster=roster_e2)

            assert_received(
                web_post,
                "web(post-restart)",
                [
                    (bob["deviceId"], p_ios["sequence"], msg_post_ios),
                    (carol["deviceId"], p_and["sequence"], msg_post_and),
                ],
            )
            assert_received(
                ios_post,
                "ios(post-restart)",
                [
                    (carol["deviceId"], p_and["sequence"], msg_post_and),
                    (alice["deviceId"], p_web["sequence"], msg_post_web),
                ],
            )
            assert_received(
                and_post,
                "android(post-restart)",
                [
                    (bob["deviceId"], p_ios["sequence"], msg_post_ios),
                    (alice["deviceId"], p_web["sequence"], msg_post_web),
                ],
            )

            s4_time = time.monotonic() - t0
            results.append(
                ScenarioResult(
                    id="S4",
                    name="Cold Restart (Process Kill + Disk Vault Unlock/Restore + Messaging)",
                    status="PASS",
                    duration_s=round(s4_time, 3),
                    details={
                        "iosPidChange": f"{old_ios_pid}->{ios.pid}",
                        "androidPidChange": f"{old_and_pid}->{android.pid}",
                        "restoredHistoryCount": 3,
                        "postRestartDirections": 6,
                    },
                )
            )
            log(
                f"[S4] PASS: Cold restart preserved history, epoch 2, security codes & "
                f"6-way messaging ({s4_time:.2f}s)"
            )

            # ------------------------------------------------------------------
            # S5 — Member Removal & Strict Forward Secrecy (Epoch 3)
            # ------------------------------------------------------------------
            t0 = time.monotonic()
            log(
                "[S5] Sealing epoch-2 positive calibration ciphertext, removing Carol (Android) "
                "-> epoch 3, and proving strict forward secrecy..."
            )
            # Seal one valid epoch-2 ciphertext locally BEFORE removal (never posted to Core)
            # so Carol's probe first proves the exact injection/decrypt path succeeds on epoch 2!
            calibration_text = "Calibration époque 2 avant éviction ✅"
            calibration_sealed = web.call("seal_local_message", text=calibration_text)
            require(
                calibration_sealed["epoch"] == 2,
                f"expected epoch 2 calibration ciphertext, got {calibration_sealed}",
            )

            roster_e3 = [
                {"deviceId": alice["deviceId"], "publicKeyHex": alice["publicKeyHex"]},
                {"deviceId": bob["deviceId"], "publicKeyHex": bob["publicKeyHex"]},
            ]
            removed = web.call(
                "remove_member",
                roomId=room_id,
                targetDeviceId=carol["deviceId"],
                currentRoster=roster_e3,
            )
            require(removed["epoch"] == 3, f"expected epoch 3 after removal, got {removed}")

            bob_e3_sync = ios.call("sync", roomId=room_id, roster=roster_e3)
            require(
                bob_e3_sync["epoch"] == 3 and bob_e3_sync["commitsApplied"] == 1,
                f"Bob failed to advance to epoch 3: {bob_e3_sync}",
            )

            msg_e3_alice = "Secret époque 3 réservé Alice & Bob 🛡️"
            msg_e3_bob = "Bien reçu à l'époque 3 depuis iOS ✅"
            s_e3_alice = web.call("send_message", roomId=room_id, text=msg_e3_alice)
            s_e3_bob = ios.call("send_message", roomId=room_id, text=msg_e3_bob)
            require(s_e3_alice["epoch"] == 3 and s_e3_bob["epoch"] == 3, "expected epoch 3 sends")

            bob_e3_msgs = ios.call("sync", roomId=room_id, roster=roster_e3)
            web_e3_msgs = web.call("sync", roomId=room_id, roster=roster_e3)
            require(
                [(m["senderDeviceId"], m["epoch"], m["text"]) for m in bob_e3_msgs["messages"]]
                == [(alice["deviceId"], 3, msg_e3_alice)],
                f"Bob epoch 3 decrypt mismatch: {bob_e3_msgs}",
            )
            require(
                [(m["senderDeviceId"], m["epoch"], m["text"]) for m in web_e3_msgs["messages"]]
                == [(bob["deviceId"], 3, msg_e3_bob)],
                f"Web epoch 3 decrypt mismatch: {web_e3_msgs}",
            )

            carol_probe = android.call(
                "probe_removed_access",
                roomId=room_id,
                roster=roster_e2,
                epoch2ValidEnvelope={
                    "epoch": 2,
                    "senderDeviceId": alice["deviceId"],
                    "ciphertextB64": calibration_sealed["ciphertextB64"],
                },
                epoch3Envelope={
                    "id": s_e3_alice["envelopeId"],
                    "epoch": 3,
                    "sequence": s_e3_alice["sequence"],
                    "senderDeviceId": alice["deviceId"],
                    "ciphertextB64": s_e3_alice["ciphertextB64"],
                },
            )
            require(
                carol_probe["calibrationDecryptedText"] == calibration_text,
                f"Epoch-2 positive calibration failed: {carol_probe}",
            )
            require(
                carol_probe["mlsDecryptRefused"] is True
                and carol_probe["mlsDecryptError"] == "EpochMismatch",
                f"OpenMLS must fail closed with exact EpochMismatch: {carol_probe}",
            )
            require(
                carol_probe["mlsForgedEpochCryptoRefused"] is True
                and carol_probe["mlsForgedEpochCryptoError"] == "AuthenticationFailed",
                f"OpenMLS group.process_message must fail closed on forged epoch=2 metadata "
                f"with exact AuthenticationFailed: {carol_probe}",
            )
            require(
                carol_probe["coreGetEpoch3Visible"] is False
                and carol_probe["coreGetStatus"] in (403, 404),
                f"Core must refuse removed Carol GET with 403/404: {carol_probe}",
            )
            require(
                carol_probe["coreSendRefused"] is True
                and carol_probe["coreSendStatus"] in (403, 404),
                f"Core must refuse removed Carol POST with 403/404: {carol_probe}",
            )

            s5_time = time.monotonic() - t0
            results.append(
                ScenarioResult(
                    id="S5",
                    name="Member Removal & Strict Forward Secrecy (Epoch 3)",
                    status="PASS",
                    duration_s=round(s5_time, 3),
                    details={
                        "epoch": 3,
                        "epoch2CalibrationVerified": True,
                        "carolCoreGetStatus": carol_probe["coreGetStatus"],
                        "carolCoreGetEpoch3Visible": carol_probe["coreGetEpoch3Visible"],
                        "carolCoreSendStatus": carol_probe["coreSendStatus"],
                        "carolMlsDecryptError": carol_probe["mlsDecryptError"],
                        "carolMlsForgedEpochCryptoError": carol_probe["mlsForgedEpochCryptoError"],
                    },
                )
            )
            log(
                f"[S5] PASS: Epoch-2 calibration decrypted; Carol evicted at epoch 3; "
                f"Core refused GET={carol_probe['coreGetStatus']} POST={carol_probe['coreSendStatus']} "
                f"& OpenMLS refused genuine epoch-3 ({carol_probe['mlsDecryptError']}) + "
                f"forged epoch-2 ({carol_probe['mlsForgedEpochCryptoError']}) ({s5_time:.2f}s)"
            )

            # ------------------------------------------------------------------
            # S6 — Cross-Platform KVKB1 Backup & Restore with Genuine Fencing
            # ------------------------------------------------------------------
            t0 = time.monotonic()
            log(
                "[S6] Running cross-platform KVKB1 backup/restore with genuine prior-incarnation "
                "fencing (Web->iOS/Android passphrase & recovery-key, iOS->Web WASM/Android passphrase)..."
            )

            # S6a: Web (Alice) seals epoch 1 passphrase backup (non-BMP UTF-8 emoji),
            # genuinely fences & closes Alice's Web incarnation, then iOS & Android restore!
            passphrase_web = "correct-horse-🔐-éclair-batterie"
            web_pass_pub = web.call(
                "publish_key_backup",
                backupEpoch=1,
                mode="passphrase",
                passphrase=passphrase_web,
                iterations=600_000,
            )
            require(
                web_pass_pub["backupEpoch"] == 1 and web_pass_pub["kdfKind"] == "passphrase",
                f"unexpected S6a publish metadata: epoch={web_pass_pub.get('backupEpoch')} "
                f"kdf={web_pass_pub.get('kdfKind')}",
            )
            alice_fenced = web.call("fence_incarnation")
            require(alice_fenced.get("fenced") is True, "Alice Web incarnation failed to fence")
            alice_fenced_marker = str(alice_fenced["fencedMarkerPath"])

            ios_restore_a = ios.call(
                "restore_key_backup",
                origin=origin,
                organisationId=org_id,
                accountId=alice_m["userId"],
                membershipId=alice_m["membershipId"],
                bearerToken=alice_m["bearerToken"],
                expectedBackupEpoch=1,
                mode="passphrase",
                passphrase=passphrase_web,
                expectedDeviceKeyHex=web_pass_pub["expectedDeviceKeyHex"],
                expectedNativeGeneration=web_pass_pub["expectedNativeGeneration"],
                vaultId=web_pass_pub["vaultId"],
                deviceId=web_pass_pub["deviceId"],
                fencedIncarnationMarkerPath=alice_fenced_marker,
                expectedFencedDeviceId=web_pass_pub["deviceId"],
                testNegativeUnfenced=True,
                testNegativeWrongSecret=True,
            )
            require(
                ios_restore_a["restoredPublicKeyHex"] == alice["publicKeyHex"],
                "iOS S6a pubkey mismatch",
            )
            require(
                ios_restore_a["restoredMasterKeyB64"] == alice["masterKeyB64"],
                "iOS S6a masterKey mismatch",
            )
            require(
                ios_restore_a["restoredSecurityCode"] == alice_code,
                "iOS S6a securityCode mismatch",
            )
            require(
                ios_restore_a.get("negativeUnfencedError") == "RestoreRequired",
                f"iOS unfenced check: {ios_restore_a}",
            )
            require(
                ios_restore_a.get("negativeWrongSecretError") == "InvalidBackupSecret",
                f"iOS wrong secret check: {ios_restore_a}",
            )

            and_restore_a = android.call(
                "restore_key_backup",
                origin=origin,
                organisationId=org_id,
                accountId=alice_m["userId"],
                membershipId=alice_m["membershipId"],
                bearerToken=alice_m["bearerToken"],
                expectedBackupEpoch=1,
                mode="passphrase",
                passphrase=passphrase_web,
                expectedDeviceKeyHex=web_pass_pub["expectedDeviceKeyHex"],
                expectedNativeGeneration=web_pass_pub["expectedNativeGeneration"],
                vaultId=web_pass_pub["vaultId"],
                deviceId=web_pass_pub["deviceId"],
                fencedIncarnationMarkerPath=alice_fenced_marker,
                expectedFencedDeviceId=web_pass_pub["deviceId"],
                testNegativeUnfenced=True,
                testNegativeWrongSecret=True,
            )
            require(
                and_restore_a["restoredPublicKeyHex"] == alice["publicKeyHex"],
                "Android S6a pubkey mismatch",
            )
            require(
                and_restore_a["restoredMasterKeyB64"] == alice["masterKeyB64"],
                "Android S6a masterKey mismatch",
            )
            require(
                and_restore_a["restoredSecurityCode"] == alice_code,
                "Android S6a securityCode mismatch",
            )
            require(
                and_restore_a.get("negativeUnfencedError") == "RestoreRequired",
                f"Android unfenced check: {and_restore_a}",
            )
            require(
                and_restore_a.get("negativeWrongSecretError") == "InvalidBackupSecret",
                f"Android wrong secret check: {and_restore_a}",
            )

            # S6b: Web second incarnation (Alice-Web-2) seals recovery-key backup (epoch 2),
            # genuinely fences & closes before iOS & Android restore!
            web_backup2 = DriverClient("web-rk-source", web_cmd, logs_dir)
            alice2 = web_backup2.call(
                "init_device",
                origin=origin,
                organisationId=org_id,
                accountId=alice_m["userId"],
                membershipId=alice_m["membershipId"],
                bearerToken=alice_m["bearerToken"],
                vaultDir=str(web_vault_2),
                displayName="Alice Web Recovery Source",
            )
            alice2_code = assert_security_code(alice2["securityCode"], "Alice2 S6b code")
            web_rk_pub = web_backup2.call("publish_key_backup", backupEpoch=2, mode="recovery-key")
            require(
                web_rk_pub["backupEpoch"] == 2
                and web_rk_pub["kdfKind"] == "recovery-key"
                and bool(web_rk_pub.get("recoveryKey")),
                f"unexpected S6b recovery-key publish metadata: epoch={web_rk_pub.get('backupEpoch')} "
                f"kdf={web_rk_pub.get('kdfKind')}",
            )
            alice2_fenced = web_backup2.call("fence_incarnation")
            require(alice2_fenced.get("fenced") is True, "Alice2 Web incarnation failed to fence")
            alice2_fenced_marker = str(alice2_fenced["fencedMarkerPath"])

            for plat, drv in (("ios", ios), ("android", android)):
                res_rk = drv.call(
                    "restore_key_backup",
                    origin=origin,
                    organisationId=org_id,
                    accountId=alice_m["userId"],
                    membershipId=alice_m["membershipId"],
                    bearerToken=alice_m["bearerToken"],
                    expectedBackupEpoch=2,
                    mode="recovery-key",
                    recoveryKey=web_rk_pub["recoveryKey"],
                    expectedDeviceKeyHex=web_rk_pub["expectedDeviceKeyHex"],
                    expectedNativeGeneration=web_rk_pub["expectedNativeGeneration"],
                    vaultId=web_rk_pub["vaultId"],
                    deviceId=web_rk_pub["deviceId"],
                    fencedIncarnationMarkerPath=alice2_fenced_marker,
                    expectedFencedDeviceId=web_rk_pub["deviceId"],
                )
                require(
                    res_rk["restoredPublicKeyHex"] == alice2["publicKeyHex"],
                    f"{plat} S6b pubkey mismatch",
                )
                require(
                    res_rk["restoredMasterKeyB64"] == alice2["masterKeyB64"],
                    f"{plat} S6b masterKey mismatch",
                )
                require(
                    res_rk["restoredSecurityCode"] == alice2_code,
                    f"{plat} S6b securityCode mismatch",
                )
                require(
                    res_rk["headerKdfKind"] == "recovery-key" and res_rk["headerIterations"] == 0,
                    f"{plat} S6b header mismatch",
                )

            # S6c: iOS (Bob) seals passphrase backup (non-BMP UTF-8 emoji), genuinely fences &
            # closes Bob's iOS incarnation, then Web restores a FRESH WASM BrowserConfidentialDevice
            # (signing & cryptographically verifying an Ed25519 statement!) and Android restores!
            passphrase_ios = "soleil-été-🛡️-clé-secrète-42"
            ios_pass_pub = ios.call(
                "publish_key_backup",
                backupEpoch=1,
                mode="passphrase",
                passphrase=passphrase_ios,
                iterations=600_000,
            )
            require(
                ios_pass_pub["backupEpoch"] == 1 and ios_pass_pub["kdfKind"] == "passphrase",
                f"unexpected S6c publish metadata: epoch={ios_pass_pub.get('backupEpoch')} "
                f"kdf={ios_pass_pub.get('kdfKind')}",
            )
            bob_fenced = ios.call("fence_incarnation")
            require(bob_fenced.get("fenced") is True, "Bob iOS incarnation failed to fence")
            bob_fenced_marker = str(bob_fenced["fencedMarkerPath"])

            web_restore_c = web.call(
                "restore_key_backup",
                origin=origin,
                organisationId=org_id,
                accountId=bob_m["userId"],
                membershipId=bob_m["membershipId"],
                bearerToken=bob_m["bearerToken"],
                expectedBackupEpoch=1,
                mode="passphrase",
                passphrase=passphrase_ios,
                expectedDeviceKeyHex=ios_pass_pub["expectedDeviceKeyHex"],
                expectedNativeGeneration=ios_pass_pub["expectedNativeGeneration"],
                vaultId=ios_pass_pub["vaultId"],
                deviceId=ios_pass_pub["deviceId"],
                fencedIncarnationMarkerPath=bob_fenced_marker,
                expectedFencedDeviceId=ios_pass_pub["deviceId"],
            )
            require(
                web_restore_c.get("wasmRestoredDeviceVerified") is True,
                "Web S6c failed WASM restored device Ed25519 sign/verify proof",
            )
            require(
                web_restore_c["restoredPublicKeyHex"] == bob["publicKeyHex"],
                "Web S6c pubkey mismatch",
            )
            require(
                web_restore_c["restoredMasterKeyB64"] == bob["masterKeyB64"],
                "Web S6c masterKey mismatch",
            )
            require(
                web_restore_c["restoredSecurityCode"] == bob_code,
                "Web S6c securityCode mismatch",
            )

            and_restore_c = android.call(
                "restore_key_backup",
                origin=origin,
                organisationId=org_id,
                accountId=bob_m["userId"],
                membershipId=bob_m["membershipId"],
                bearerToken=bob_m["bearerToken"],
                expectedBackupEpoch=1,
                mode="passphrase",
                passphrase=passphrase_ios,
                expectedDeviceKeyHex=ios_pass_pub["expectedDeviceKeyHex"],
                expectedNativeGeneration=ios_pass_pub["expectedNativeGeneration"],
                vaultId=ios_pass_pub["vaultId"],
                deviceId=ios_pass_pub["deviceId"],
                fencedIncarnationMarkerPath=bob_fenced_marker,
                expectedFencedDeviceId=ios_pass_pub["deviceId"],
            )
            require(
                and_restore_c["restoredPublicKeyHex"] == bob["publicKeyHex"],
                "Android S6c pubkey mismatch",
            )
            require(
                and_restore_c["restoredMasterKeyB64"] == bob["masterKeyB64"],
                "Android S6c masterKey mismatch",
            )
            require(
                and_restore_c["restoredSecurityCode"] == bob_code,
                "Android S6c securityCode mismatch",
            )

            s6_time = time.monotonic() - t0
            results.append(
                ScenarioResult(
                    id="S6",
                    name="Cross-Platform KVKB1 Backup & Restore (Fenced Passphrase + Recovery-Key)",
                    status="PASS",
                    duration_s=round(s6_time, 3),
                    details={
                        "webPassphraseToIosAndroid": "PASS",
                        "webRecoveryKeyToIosAndroid": "PASS",
                        "iosPassphraseToWebWasmVerifiedAndAndroid": "PASS",
                        "genuinePriorIncarnationFencing": True,
                        "negativeGuardrails": [
                            "RestoreRequired(unfenced)",
                            "InvalidBackupSecret(wrong-secret)",
                        ],
                    },
                )
            )
            log(
                f"[S6] PASS: Fenced Web->iOS/Android (passphrase + recovery-key) & "
                f"iOS->Web(WASM restore+Ed25519)/Android restored byte-exact ({s6_time:.2f}s)"
            )

        finally:
            for client in (web, web_backup2, ios, android):
                if client is not None:
                    with contextlib.suppress(OSError, subprocess.SubprocessError):
                        client.force_close()
            if core is not None:
                with contextlib.suppress(OSError, subprocess.SubprocessError):
                    core.stop()
            with contextlib.suppress(OSError, subprocess.SubprocessError):
                pg.stop()

    # ------------------------------------------------------------------
    # S7 — REL-10 Cleanliness Gate (runs after $TMPDIR teardown!)
    # ------------------------------------------------------------------
    t0 = time.monotonic()
    log("[S7] Running REL-10 cleanliness checks on apps/ios and apps/android...")
    ios_gate = subprocess.run(
        [
            sys.executable,
            str(REPO_ROOT / "apps" / "ios" / "scripts" / "ci" / "check-app-resources.py"),
            str(REPO_ROOT / "apps" / "ios"),
        ],
        cwd=REPO_ROOT,
        capture_output=True,
        text=True,
        check=False,
    )
    require(
        ios_gate.returncode == 0,
        f"iOS REL-10 gate failed:\n{ios_gate.stdout}\n{ios_gate.stderr}",
    )

    and_gate = subprocess.run(
        [
            sys.executable,
            str(REPO_ROOT / "apps" / "android" / "scripts" / "ci" / "check-app-resources.py"),
            str(REPO_ROOT / "apps" / "android"),
        ],
        cwd=REPO_ROOT,
        capture_output=True,
        text=True,
        check=False,
    )
    require(
        and_gate.returncode == 0,
        f"Android REL-10 gate failed:\n{and_gate.stdout}\n{and_gate.stderr}",
    )

    s7_time = time.monotonic() - t0
    results.append(
        ScenarioResult(
            id="S7",
            name="REL-10 Cleanliness Gate (apps/ios & apps/android)",
            status="PASS",
            duration_s=round(s7_time, 3),
            details={
                "iosCheckAppResources": ios_gate.stdout.strip(),
                "androidCheckAppResources": and_gate.stdout.strip(),
                "releaseBinaryDG3Scope": (
                    "not evaluated by default; pass release archive flags to check-app-resources.py in CI"
                ),
            },
        )
    )
    log(f"[S7] PASS: Both apps/ios and apps/android REL-10 gates clean ({s7_time:.2f}s)")

    total_duration = round(time.monotonic() - t_total, 3)
    summary: dict[str, Any] = {
        "gate": "G-12",
        "milestone": "E2EE-1",
        "status": "PASS",
        "totalDurationSeconds": total_duration,
        "scenarios": [
            {
                "id": r.id,
                "name": r.name,
                "status": r.status,
                "durationSeconds": r.duration_s,
                "details": r.details,
            }
            for r in results
        ],
    }

    if report_json_path is not None:
        report_json_path.parent.mkdir(parents=True, exist_ok=True)
        report_json_path.write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")

    log("\n=== G-12 3-Way Live Interop Summary (Milestone E2EE-1) ===")
    for r in results:
        log(f"  [{r.status}] {r.id}: {r.name} ({r.duration_s:.2f}s)")
    log(f"Total elapsed: {total_duration:.2f}s")
    log(json.dumps(summary, indent=2))
    return summary


def main() -> None:
    signal.signal(signal.SIGTERM, _handle_sigterm)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--report-json",
        type=Path,
        default=None,
        help="Optional path to write the structured JSON summary report.",
    )
    args = parser.parse_args()
    run_all_scenarios(args.report_json)


if __name__ == "__main__":
    main()
