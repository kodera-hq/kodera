#!/usr/bin/env python3
"""Deterministically partition `apps/server/tests` across N parallel CI shards.

Directories carrying whole-directory pytest session invariants (`tests/first_slice`
and `tests/job_queue`) stay intact as single shard units so their `conftest.py`
population checks see every scenario/acceptance row in one run. All remaining
`test_*.py` / `*_test.py` modules are greedily balanced by measured duration.

To refresh pytest-shard-timings.json, use the four timestamped pytest job logs
from each of three successful main runs of ci.yml calling ci-server.yml. Start
at "collected ... items". Charge the interval ending at each progress line to
its printed module (carry the module over wrapped lines). Sum repeated modules
and atomic suite members within each run. Record the per-unit median across
runs in seconds to three decimal places, sorted by path, with run URLs and UTC
dates. Collection, runner setup and post-test steps are outside these estimates.

    uv run python scripts/ci/select_pytest_shard.py --shard 0 --total 4
    uv run python scripts/ci/select_pytest_shard.py --selftest
"""

from __future__ import annotations

import argparse
import io
import json
import math
import sys
from contextlib import redirect_stderr
from pathlib import Path
from tempfile import TemporaryDirectory

SERVER_ROOT = Path(__file__).resolve().parents[2]
TIMINGS_FILE = Path(__file__).with_name("pytest-shard-timings.json")
# The December 2026 sample totals about 1,400 bytes of tests per elapsed second.
BYTES_PER_SECOND = 1_400
ATOMIC_SUITES = ("tests/first_slice", "tests/job_queue")


def is_test_module(path: Path) -> bool:
    name = path.name
    return path.is_file() and (
        (name.startswith("test_") and name.endswith(".py"))
        or (name.endswith("_test.py") and name != "conftest.py")
    )


def discover_test_modules(tests_root: Path) -> list[Path]:
    return sorted(p for p in tests_root.rglob("*.py") if is_test_module(p))


def unit_sizes(server_root: Path) -> dict[str, int]:
    tests_root = server_root / "tests"
    if not tests_root.is_dir():
        raise RuntimeError(f"tests directory missing under {server_root}")

    sizes: dict[str, int] = {}
    for module in discover_test_modules(tests_root):
        relative = module.relative_to(server_root)
        target = next(
            (suite for suite in ATOMIC_SUITES if relative.is_relative_to(suite)),
            relative.as_posix(),
        )
        sizes[target] = sizes.get(target, 0) + module.stat().st_size
    return sizes


def partition(server_root: Path, total: int, timings_file: Path = TIMINGS_FILE) -> list[list[str]]:
    if total < 1:
        raise ValueError("total shards must be >= 1")
    sizes = unit_sizes(server_root)
    if len(sizes) < total:
        raise ValueError(f"cannot split {len(sizes)} test units across {total} non-empty shards")

    recorded = json.loads(timings_file.read_text(encoding="utf-8"))["seconds"]
    stale = recorded.keys() - sizes.keys()
    if stale:
        print(
            f"Ignoring obsolete pytest shard timings: {', '.join(sorted(stale))}", file=sys.stderr
        )

    weights: dict[str, float] = {}
    for target, size in sizes.items():
        seconds = recorded.get(target, max(1, size) / BYTES_PER_SECOND)
        if type(seconds) not in (int, float) or not math.isfinite(seconds) or seconds <= 0:
            raise ValueError(f"expected a positive, finite duration in seconds for {target!r}")
        weights[target] = seconds

    loads = [0.0] * total
    shards: list[list[str]] = [[] for _ in range(total)]
    for target, weight in sorted(weights.items(), key=lambda item: (-item[1], item[0])):
        idx = min(range(total), key=lambda i: (loads[i], i))
        shards[idx].append(target)
        loads[idx] += weight
    return [sorted(shard) for shard in shards]


def expand_target(server_root: Path, target: str) -> set[str]:
    candidate = server_root / target
    if candidate.is_dir():
        return {m.relative_to(server_root).as_posix() for m in discover_test_modules(candidate)}
    if is_test_module(candidate):
        return {candidate.relative_to(server_root).as_posix()}
    raise RuntimeError(f"shard target {target!r} is neither a test directory nor a test module")


def check_timing_fixture() -> None:
    with TemporaryDirectory() as tmp:
        root = Path(tmp)
        queue = root / "tests/job_queue"
        queue.mkdir(parents=True)
        for name in ("test_a.py", "test_b.py"):
            (queue / name).touch()

        # The tiny queue suite and the larger new file both take 20 seconds.
        # The two unmeasured files exercise the fallback at different sizes.
        recorded = {"tests/job_queue": 20, "tests/test_removed.py": 100}
        actual = {"tests/job_queue": 20, "tests/test_new.py": 20}
        (root / "tests/test_new.py").write_bytes(b" " * (20 * BYTES_PER_SECOND))
        for index in range(4):
            target = f"tests/test_{index}.py"
            (root / target).write_bytes(b" " * (10 * BYTES_PER_SECOND))
            actual[target] = 10
            if index < 3:
                recorded[target] = 10

        timings_file = root / "timings.json"
        timings_file.write_text(json.dumps({"seconds": recorded}), encoding="utf-8")
        warnings = io.StringIO()
        with redirect_stderr(warnings):
            shards = partition(root, 4, timings_file)
        if "tests/test_removed.py" not in warnings.getvalue():
            sys.exit("select_pytest_shard selftest: missing obsolete timing warning")
        if sorted(t for shard in shards for t in shard) != sorted(actual):
            sys.exit("select_pytest_shard selftest: timing fixture lost or added targets")
        if any(sum(actual[t] for t in shard) != 20 for shard in shards):
            sys.exit("select_pytest_shard selftest: heavy suite or unmeasured module unbalanced")


def selftest(server_root: Path, total: int = 4) -> None:
    expected = {
        m.relative_to(server_root).as_posix() for m in discover_test_modules(server_root / "tests")
    }
    if not expected:
        sys.exit("select_pytest_shard selftest: discovered zero test modules")

    first = partition(server_root, total)
    second = partition(server_root, total)
    if first != second:
        sys.exit("select_pytest_shard selftest: partition is not deterministic")

    seen: set[str] = set()
    for idx, shard in enumerate(first):
        if not shard:
            sys.exit(f"select_pytest_shard selftest: shard {idx} is empty")
        for target in shard:
            members = expand_target(server_root, target)
            overlap = seen & members
            if overlap:
                sys.exit(
                    f"select_pytest_shard selftest: shard {idx} repeats modules {sorted(overlap)[:5]}"
                )
            seen |= members

    missing = expected - seen
    extra = seen - expected
    if missing or extra:
        sys.exit(
            f"select_pytest_shard selftest: coverage mismatch missing={sorted(missing)[:5]} extra={sorted(extra)[:5]}"
        )

    for suite in ATOMIC_SUITES:
        holders = [idx for idx, shard in enumerate(first) if suite in shard]
        if len(holders) != 1:
            sys.exit(
                f"select_pytest_shard selftest: atomic suite {suite} must appear in exactly 1 shard, got {holders}"
            )

    try:
        partition(server_root, 0)
    except ValueError:
        pass
    else:
        sys.exit("select_pytest_shard selftest: total=0 was not refused")

    check_timing_fixture()
    print(
        f"OK: {len(expected)} test modules partitioned across {total} disjoint shards with zero omissions"
    )


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=SERVER_ROOT)
    parser.add_argument("--shard", type=int, default=None)
    parser.add_argument("--total", type=int, default=4)
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args(argv)

    root = args.root.resolve()
    if args.selftest:
        selftest(root, total=args.total)
        return 0

    if args.shard is None or args.total < 1 or not (0 <= args.shard < args.total):
        sys.exit(f"select_pytest_shard: --shard must be in 0..{args.total - 1} (got {args.shard})")

    shards = partition(root, args.total)
    for target in shards[args.shard]:
        print(target)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
