#!/usr/bin/env python3
"""G-12 3-Way Live Confidential Interop Harness (Web <-> iOS <-> Android).

Boots a real local Core HTTP server (KODERA_E2EE_RELAY_ENABLED=true) against a
disposable PostgreSQL database, builds libkodera_rs_ffi + UniFFI Swift/Kotlin
bindings strictly inside $TMPDIR, compiles ephemeral iOS (SwiftPM) and Android
(Gradle Kotlin/JVM) drivers strictly inside $TMPDIR, and executes all 7 mandatory
live scenarios (S1-S7) with zero mocks and zero REL-10 leakage into apps/ios or
apps/android.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import secrets
import shutil
import socket
import subprocess
import sys
import tempfile
import time
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any
from uuid import uuid4

HERE = Path(__file__).resolve().parent
REPO_ROOT = HERE.parents[2]
SERVER_ROOT = REPO_ROOT / "apps" / "server"
IOS_PACKAGES = REPO_ROOT / "apps" / "ios" / "packages"
ANDROID_ROOT = REPO_ROOT / "apps" / "android"
FFI_TARGET_DEBUG = REPO_ROOT / "target" / "debug"
UNIFFI_CONFIG = REPO_ROOT / "packages" / "kodera-rs-ffi" / "uniffi.toml"

SECURITY_CODE_RE = re.compile(r"^[0-9]{4}$")


def log(msg: str) -> None:
    print(msg, flush=True)


def require(cond: bool, msg: str) -> None:
    if not cond:
        raise AssertionError(msg)


def free_loopback_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return int(sock.getsockname()[1])


def find_server_python() -> list[str]:
    override = os.environ.get("KODERA_SERVER_PYTHON")
    if override and Path(override).is_file():
        return [override]
    candidates = [
        SERVER_ROOT / ".venv" / "bin" / "python",
        REPO_ROOT.parent / "kodera-monorepo" / "apps" / "server" / ".venv" / "bin" / "python",
        Path.home() / "Desktop" / "Code" / "kodera-monorepo" / "apps" / "server" / ".venv" / "bin" / "python",
    ]
    for candidate in candidates:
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
        ["docker", "images", "--format", "{{.Repository}}:{{.Tag}}"],
        check=True,
        capture_output=True,
        text=True,
    )
    images = [line.strip() for line in res.stdout.splitlines() if line.strip()]
    for preferred in ("postgres:16-alpine", "postgres:16", "postgres:18.7-alpine", "postgres:18-alpine"):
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

        subprocess.run(
            [
                "docker",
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

        deadline = time.monotonic() + 60
        while time.monotonic() < deadline:
            probe = subprocess.run(
                ["docker", "exec", name, "pg_isready", "-U", "kodera", "-d", db_name],
                capture_output=True,
                text=True,
            )
            if probe.returncode == 0:
                self.database_url = f"postgresql://kodera:{password}@127.0.0.1:{port}/{db_name}"
                return self.database_url
            time.sleep(0.25)
        raise RuntimeError(f"Disposable PostgreSQL container {name} did not become ready in time")

    def stop(self) -> None:
        if self.container_name:
            subprocess.run(
                ["docker", "rm", "-f", "-v", self.container_name],
                capture_output=True,
                text=True,
            )
            self.container_name = None


class CoreServerProcess:
    def __init__(self, tmp_dir: Path, database_url: str) -> None:
        self.tmp_dir = tmp_dir
        self.database_url = database_url
        self.port = free_loopback_port()
        self.ready_file = tmp_dir / "core_ready.json"
        self.log_file = tmp_dir / "core_server.log"
        self.proc: subprocess.Popen[str] | None = None
        self.metadata: dict[str, Any] = {}

    def start(self) -> dict[str, Any]:
        py_cmd = find_server_python()
        cmd = [
            *py_cmd,
            str(HERE / "core_server.py"),
            "--server-root",
            str(SERVER_ROOT),
            "--database-url",
            self.database_url,
            "--port",
            str(self.port),
            "--ready-file",
            str(self.ready_file),
        ]
        log_handle = self.log_file.open("w", encoding="utf-8")
        clean_env = {
            k: os.environ[k]
            for k in ("PATH", "HOME", "TMPDIR", "LANG", "LC_ALL")
            if k in os.environ
        }
        self.proc = subprocess.Popen(
            cmd,
            stdout=log_handle,
            stderr=subprocess.STDOUT,
            text=True,
            env=clean_env,
        )
        deadline = time.monotonic() + 90
        while time.monotonic() < deadline:
            if self.ready_file.is_file():
                self.metadata = json.loads(self.ready_file.read_text(encoding="utf-8"))
                return self.metadata
            if self.proc.poll() is not None:
                output = self.log_file.read_text(encoding="utf-8")
                raise RuntimeError(f"Core server exited prematurely ({self.proc.returncode}):\n{output}")
            time.sleep(0.2)
        output = self.log_file.read_text(encoding="utf-8")
        raise RuntimeError(f"Core server timed out waiting for readiness:\n{output}")

    def stop(self) -> None:
        if self.proc is not None:
            if self.proc.poll() is None:
                self.proc.terminate()
                try:
                    self.proc.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    self.proc.kill()
                    self.proc.wait(timeout=5)
            self.proc = None


class DriverClient:
    """Line-delimited JSON-RPC driver process wrapper."""

    def __init__(self, name: str, cmd: list[str], env: dict[str, str] | None = None) -> None:
        self.name = name
        self.cmd = cmd
        merged_env = os.environ.copy()
        if env:
            merged_env.update(env)
        self.proc = subprocess.Popen(
            cmd,
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            bufsize=1,
            env=merged_env,
        )

    @property
    def pid(self) -> int:
        return self.proc.pid

    def call(self, op: str, **kwargs: Any) -> dict[str, Any]:
        if self.proc.poll() is not None:
            stderr = self.proc.stderr.read() if self.proc.stderr else ""
            raise RuntimeError(f"[{self.name}] process died before op={op}: {stderr}")
        payload = {"op": op, **kwargs}
        assert self.proc.stdin is not None and self.proc.stdout is not None
        self.proc.stdin.write(json.dumps(payload) + "\n")
        self.proc.stdin.flush()
        line = self.proc.stdout.readline()
        if not line:
            stderr = self.proc.stderr.read() if self.proc.stderr else ""
            raise RuntimeError(f"[{self.name}] EOF waiting for op={op} (rc={self.proc.poll()}): {stderr}")
        resp = json.loads(line)
        if not resp.get("ok"):
            raise RuntimeError(f"[{self.name}] op={op} failed: {resp.get('error')}")
        return resp

    def shutdown_and_wait(self) -> int:
        if self.proc.poll() is None:
            try:
                self.call("shutdown")
            except Exception:
                self.proc.terminate()
            try:
                return self.proc.wait(timeout=10)
            except subprocess.TimeoutExpired:
                self.proc.kill()
                return self.proc.wait(timeout=5)
        return self.proc.returncode or 0

    def force_close(self) -> None:
        if self.proc.poll() is None:
            self.proc.terminate()
            try:
                self.proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                self.proc.kill()
                self.proc.wait(timeout=5)


def build_rust_ffi_and_bindings(bindgen_dir: Path) -> Path:
    log("[setup] Building libkodera_rs_ffi.dylib and kodera-ffi-bindgen...")
    subprocess.run(
        ["cargo", "build", "--locked", "--offline", "-p", "kodera-rs-ffi", "--lib"],
        cwd=REPO_ROOT,
        check=True,
    )
    subprocess.run(
        [
            "cargo",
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
    jvm_uniffi_cfg.write_text(
        UNIFFI_CONFIG.read_text(encoding="utf-8").replace("android = true", "android = false"),
        encoding="utf-8",
    )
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
    # SwiftPM requires at least one source file in a C target.
    (pkg_dir / "Sources" / "KoderaCryptoFFI" / "shim.c").write_text("void g12_ffi_shim(void) {}\n", encoding="utf-8")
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
    subprocess.run(
        [
            "swift",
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
            "swift",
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


def clean_android_module_builds() -> None:
    for rel in ("domain/build", "client/build"):
        target = ANDROID_ROOT / rel
        if target.exists():
            shutil.rmtree(target)


def build_android_driver(tmp_dir: Path, bindgen_dir: Path) -> Path:
    log("[setup] Building :domain:jar :client:jar and ephemeral Android Kotlin/JVM driver in $TMPDIR...")
    gradlew = ANDROID_ROOT / "gradlew"
    subprocess.run(
        [str(gradlew), "--no-daemon", ":domain:jar", ":client:jar"],
        cwd=ANDROID_ROOT,
        check=True,
    )
    domain_jar = ANDROID_ROOT / "domain" / "build" / "libs" / "domain.jar"
    client_jar = ANDROID_ROOT / "client" / "build" / "libs" / "client.jar"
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
    # Clean module build directories immediately after copying jars out to $TMPDIR.
    clean_android_module_builds()

    shutil.copy2(bindgen_dir / "io" / "kodera" / "crypto" / "kodera_crypto.kt", src_crypto / "kodera_crypto.kt")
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
        isinstance(code, list) and len(code) == 8 and all(isinstance(g, str) and SECURITY_CODE_RE.match(g) for g in code),
        f"{label}: invalid 8x4 security code: {code!r}",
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
    ios: DriverClient | None = None
    android: DriverClient | None = None
    t_total = time.monotonic()

    with tempfile.TemporaryDirectory(prefix="kodera-g12-") as tmp_str:
        tmp_dir = Path(tmp_str)
        try:
            # Infrastructure setup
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
            ios_vault = tmp_dir / "vault_ios"
            android_vault = tmp_dir / "vault_android"

            ios_env = {
                "KODERA_E2EE_RELAY_ENABLED": "true",
                "DYLD_LIBRARY_PATH": str(FFI_TARGET_DEBUG.resolve()),
            }
            android_env = {
                "JAVA_OPTS": f"-Djna.library.path={FFI_TARGET_DEBUG.resolve()}",
            }

            web = DriverClient("web", ["node", str(HERE / "drivers" / "web" / "driver.mjs")])
            ios = DriverClient("ios", [str(ios_bin)], env=ios_env)
            android = DriverClient("android", [str(android_bin)], env=android_env)

            # ------------------------------------------------------------------
            # S1 — Device Registration & Verification Bundles
            # ------------------------------------------------------------------
            t0 = time.monotonic()
            log("[S1] Registering devices, publishing KeyPackages & verification bundles (Web, iOS, Android)...")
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
            require(len({alice["deviceId"], bob["deviceId"], carol["deviceId"]}) == 3, "duplicate deviceIds")
            s1_time = time.monotonic() - t0
            log(
                f"[S1] Devices admitted: Alice={alice['deviceId'][:8]}.. Bob={bob['deviceId'][:8]}.. "
                f"Carol={carol['deviceId'][:8]}.. ({s1_time:.2f}s)"
            )

            # ------------------------------------------------------------------
            # S2 — Room Creation & 3-Way Admission (+ S1 3x3 discoverRoom Security Code Parity)
            # ------------------------------------------------------------------
            t0 = time.monotonic()
            log("[S2] Creating confidential room on Web (epoch 0), admitting iOS (epoch 1) & Android (epoch 2)...")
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
            require(carol_joined["epoch"] == 2, f"Carol Android expected epoch 2, got {carol_joined}")

            # Verify 3x3 live discoverRoom + local Ed25519 verification + byte-exact 8x4 security codes!
            expected_codes = {
                alice["deviceId"]: alice_code,
                bob["deviceId"]: bob_code,
                carol["deviceId"]: carol_code,
            }
            for platform_name, driver in (("web", web), ("ios", ios), ("android", android)):
                disc = driver.call("discover_room", roomId=room_id)
                require(disc["epoch"] == 2, f"{platform_name} discovery epoch != 2: {disc}")
                require(disc["rekeyRequired"] is False, f"{platform_name} unexpected rekeyRequired")
                require(set(disc["deviceIds"]) == set(expected_codes.keys()), f"{platform_name} deviceIds mismatch")
                for dev_id, expected_code in expected_codes.items():
                    entry = disc["devices"][dev_id]
                    require(
                        entry["state"] == "signed",
                        f"{platform_name} saw device {dev_id} as {entry['state']} (expected signed)",
                    )
                    require(
                        entry["securityCode"] == expected_code,
                        f"{platform_name} 8x4 code mismatch for {dev_id}: {entry['securityCode']} != {expected_code}",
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
                    details={"roomId": room_id, "epoch": 2, "bobCommitsCaughtUp": bob_joined["commitsApplied"]},
                )
            )
            log(f"[S2] PASS: All 3 platforms joined room {room_id[:8]}.. at epoch 2 & matched 9/9 8x4 codes ({s2_time:.2f}s)")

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

            def assert_received(sync_res: dict[str, Any], receiver: str, expected_list: list[tuple[str, int, str]]) -> None:
                got = [(m["senderDeviceId"], m["sequence"], m["text"]) for m in sync_res["messages"]]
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
            log("[S4] Terminating iOS and Android driver processes and relaunching cold from disk vaults...")
            old_ios_pid = ios.pid
            old_and_pid = android.pid
            ios_rc = ios.shutdown_and_wait()
            and_rc = android.shutdown_and_wait()
            require(ios_rc == 0 and and_rc == 0, f"clean shutdown failed: ios={ios_rc}, android={and_rc}")

            ios = DriverClient("ios-restarted", [str(ios_bin)], env=ios_env)
            android = DriverClient("android-restarted", [str(android_bin)], env=android_env)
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
            require(ios_restored["epoch"] == 2 and ios_restored["historyCount"] == 3, f"iOS cold restore mismatch: {ios_restored}")
            require(and_restored["epoch"] == 2 and and_restored["historyCount"] == 3, f"Android cold restore mismatch: {and_restored}")
            require(ios_restored["historyTexts"] == [msg_web, msg_ios, msg_android], f"iOS history mismatch: {ios_restored['historyTexts']}")
            require(and_restored["historyTexts"] == [msg_web, msg_ios, msg_android], f"Android history mismatch: {and_restored['historyTexts']}")
            require(ios_restored["securityCode"] == bob_code, "iOS code drifted after cold restart")
            require(and_restored["securityCode"] == carol_code, "Android code drifted after cold restart")

            # Exchange fresh messages post-restart across all 3 platforms!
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
            log(f"[S4] PASS: Cold restart preserved history, epoch 2, security codes & 6-way messaging ({s4_time:.2f}s)")

            # ------------------------------------------------------------------
            # S5 — Member Removal & Forward Secrecy (Epoch 3)
            # ------------------------------------------------------------------
            t0 = time.monotonic()
            log("[S5] Removing Carol (Android) from room -> epoch 3, verifying Alice<->Bob messaging & forward secrecy...")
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

            # Prove BOTH Core access refusal (403/404 concealment) AND local OpenMLS cryptographic
            # forward secrecy (passing Carol's stale epoch-2 roster so she hits the actual epoch-3
            # cryptographic barrier!).
            carol_probe = android.call(
                "probe_removed_access",
                roomId=room_id,
                roster=roster_e2,
                epoch3Envelope={
                    "id": s_e3_alice["envelopeId"],
                    "epoch": 3,
                    "sequence": s_e3_alice["sequence"],
                    "senderDeviceId": alice["deviceId"],
                    "ciphertextB64": s_e3_alice["ciphertextB64"],
                },
            )
            require(
                carol_probe["coreGetEpoch3Visible"] is False
                and carol_probe["coreGetStatus"] in (403, 404),
                f"Core failed to refuse removed Carol GET: {carol_probe}",
            )
            require(
                carol_probe["coreSendRefused"] is True
                and carol_probe["coreSendStatus"] in (403, 404, 409),
                f"Core failed to refuse removed Carol send: {carol_probe}",
            )
            require(
                carol_probe["mlsDecryptRefused"] is True,
                f"OpenMLS failed to refuse epoch 3 decrypt for removed Carol: {carol_probe}",
            )

            s5_time = time.monotonic() - t0
            results.append(
                ScenarioResult(
                    id="S5",
                    name="Member Removal & Forward Secrecy (Epoch 3)",
                    status="PASS",
                    duration_s=round(s5_time, 3),
                    details={
                        "epoch": 3,
                        "carolCoreGetStatus": carol_probe["coreGetStatus"],
                        "carolCoreGetEpoch3Visible": carol_probe["coreGetEpoch3Visible"],
                        "carolCoreSendStatus": carol_probe["coreSendStatus"],
                        "carolMlsDecryptError": carol_probe["mlsDecryptError"],
                    },
                )
            )
            log(
                f"[S5] PASS: Carol evicted at epoch 3; Alice<->Bob active; Carol blocked by Core "
                f"(send HTTP {carol_probe['coreSendStatus']}) & OpenMLS ({carol_probe['mlsDecryptError']}) ({s5_time:.2f}s)"
            )

            # ------------------------------------------------------------------
            # S6 — Cross-Platform KVKB1 Backup & Restore (Web <-> iOS <-> Android)
            # ------------------------------------------------------------------
            t0 = time.monotonic()
            log("[S6] Running cross-platform KVKB1 backup/restore (Web->iOS/Android passphrase & recovery-key, iOS->Web/Android passphrase)...")

            # S6a: Web (Alice) seals passphrase backup with non-BMP UTF-8 emoji -> iOS & Android restore
            passphrase_web = "correct-horse-🔐-éclair-batterie"
            web_pass_pub = web.call(
                "publish_key_backup",
                backupEpoch=1,
                mode="passphrase",
                passphrase=passphrase_web,
                iterations=600_000,
            )
            require(web_pass_pub["backupEpoch"] == 1 and web_pass_pub["kdfKind"] == "passphrase", str(web_pass_pub))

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
                testNegativeUnfenced=True,
                testNegativeWrongSecret=True,
            )
            require(ios_restore_a["restoredPublicKeyHex"] == alice["publicKeyHex"], "iOS S6a pubkey mismatch")
            require(ios_restore_a["restoredMasterKeyB64"] == alice["masterKeyB64"], "iOS S6a masterKey mismatch")
            require(ios_restore_a["restoredSecurityCode"] == alice_code, "iOS S6a securityCode mismatch")
            require("restorerequired" in ios_restore_a.get("negativeUnfencedError", "").lower(), f"iOS unfenced check: {ios_restore_a}")
            require("invalidbackupsecret" in ios_restore_a.get("negativeWrongSecretError", "").lower(), f"iOS wrong secret check: {ios_restore_a}")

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
                testNegativeUnfenced=True,
                testNegativeWrongSecret=True,
            )
            require(and_restore_a["restoredPublicKeyHex"] == alice["publicKeyHex"], "Android S6a pubkey mismatch")
            require(and_restore_a["restoredMasterKeyB64"] == alice["masterKeyB64"], "Android S6a masterKey mismatch")
            require(and_restore_a["restoredSecurityCode"] == alice_code, "Android S6a securityCode mismatch")
            require("RestoreRequired" in and_restore_a.get("negativeUnfencedError", ""), f"Android unfenced check: {and_restore_a}")
            require("InvalidBackupSecret" in and_restore_a.get("negativeWrongSecretError", ""), f"Android wrong secret check: {and_restore_a}")

            # S6b: Web (Alice) seals recovery-key backup (epoch 2) -> iOS & Android restore
            web_rk_pub = web.call("publish_key_backup", backupEpoch=2, mode="recovery-key")
            require(web_rk_pub["backupEpoch"] == 2 and web_rk_pub["kdfKind"] == "recovery-key", str(web_rk_pub))
            require(bool(web_rk_pub.get("recoveryKey")), "missing recovery key")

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
                )
                require(res_rk["restoredPublicKeyHex"] == alice["publicKeyHex"], f"{plat} S6b pubkey mismatch")
                require(res_rk["restoredMasterKeyB64"] == alice["masterKeyB64"], f"{plat} S6b masterKey mismatch")
                require(res_rk["restoredSecurityCode"] == alice_code, f"{plat} S6b securityCode mismatch")
                require(res_rk["headerKdfKind"] == "recovery-key" and res_rk["headerIterations"] == 0, f"{plat} S6b header mismatch")

            # S6c: iOS (Bob) seals passphrase backup with non-BMP UTF-8 emoji -> Web & Android restore!
            passphrase_ios = "soleil-été-🛡️-clé-secrète-42"
            ios_pass_pub = ios.call(
                "publish_key_backup",
                backupEpoch=1,
                mode="passphrase",
                passphrase=passphrase_ios,
                iterations=600_000,
            )
            require(ios_pass_pub["backupEpoch"] == 1 and ios_pass_pub["kdfKind"] == "passphrase", str(ios_pass_pub))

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
            )
            require(web_restore_c["restoredPublicKeyHex"] == bob["publicKeyHex"], "Web S6c pubkey mismatch")
            require(web_restore_c["restoredMasterKeyB64"] == bob["masterKeyB64"], "Web S6c masterKey mismatch")
            require(web_restore_c["restoredSecurityCode"] == bob_code, "Web S6c securityCode mismatch")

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
            )
            require(and_restore_c["restoredPublicKeyHex"] == bob["publicKeyHex"], "Android S6c pubkey mismatch")
            require(and_restore_c["restoredMasterKeyB64"] == bob["masterKeyB64"], "Android S6c masterKey mismatch")
            require(and_restore_c["restoredSecurityCode"] == bob_code, "Android S6c securityCode mismatch")

            s6_time = time.monotonic() - t0
            results.append(
                ScenarioResult(
                    id="S6",
                    name="Cross-Platform KVKB1 Backup & Restore (Passphrase UTF-8 + Recovery-Key)",
                    status="PASS",
                    duration_s=round(s6_time, 3),
                    details={
                        "webPassphraseToIosAndroid": "PASS",
                        "webRecoveryKeyToIosAndroid": "PASS",
                        "iosPassphraseToWebAndroid": "PASS",
                        "negativeGuardrails": ["RestoreRequired(unfenced)", "InvalidBackupSecret(wrong-secret)"],
                    },
                )
            )
            log(f"[S6] PASS: Web->iOS/Android (passphrase + recovery-key) & iOS->Web/Android restored byte-exact ({s6_time:.2f}s)")

        finally:
            for drv in (web, ios, android):
                if drv is not None:
                    drv.force_close()
            if core is not None:
                core.stop()
            pg.stop()
            clean_android_module_builds()

    # ------------------------------------------------------------------
    # S7 — REL-10 & D-G3 Cleanliness Gate (runs after $TMPDIR teardown!)
    # ------------------------------------------------------------------
    t0 = time.monotonic()
    log("[S7] Running REL-10 cleanliness checks on apps/ios and apps/android...")
    ios_gate = subprocess.run(
        [sys.executable, str(REPO_ROOT / "apps" / "ios" / "scripts" / "ci" / "check-app-resources.py"), str(REPO_ROOT / "apps" / "ios")],
        cwd=REPO_ROOT,
        capture_output=True,
        text=True,
    )
    require(ios_gate.returncode == 0, f"iOS REL-10 gate failed:\n{ios_gate.stdout}\n{ios_gate.stderr}")

    and_gate = subprocess.run(
        [sys.executable, str(REPO_ROOT / "apps" / "android" / "scripts" / "ci" / "check-app-resources.py"), str(REPO_ROOT / "apps" / "android")],
        cwd=REPO_ROOT,
        capture_output=True,
        text=True,
    )
    require(and_gate.returncode == 0, f"Android REL-10 gate failed:\n{and_gate.stdout}\n{and_gate.stderr}")

    s7_time = time.monotonic() - t0
    results.append(
        ScenarioResult(
            id="S7",
            name="REL-10 & D-G3 Cleanliness Gate (apps/ios & apps/android)",
            status="PASS",
            duration_s=round(s7_time, 3),
            details={
                "iosCheckAppResources": ios_gate.stdout.strip(),
                "androidCheckAppResources": and_gate.stdout.strip(),
            },
        )
    )
    log(f"[S7] PASS: Both apps/ios and apps/android REL-10 gates clean ({s7_time:.2f}s)")

    summary = {
        "gate": "G-12",
        "milestone": "E2EE-1",
        "status": "PASS",
        "totalDurationSeconds": round(time.monotonic() - t_total, 3),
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
    log(f"Total elapsed: {summary['totalDurationSeconds']:.2f}s")
    log(json.dumps(summary, indent=2))
    return summary


def main() -> None:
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
