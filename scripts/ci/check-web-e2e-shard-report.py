#!/usr/bin/env python3
"""Verify that a Playwright JSON report came from the assigned non-empty E2E shard.

Usage:
    python3 scripts/ci/check-web-e2e-shard-report.py --report PATH --shard N --total T
    python3 scripts/ci/check-web-e2e-shard-report.py --selftest
"""

from __future__ import annotations

import argparse
import json
import sys
import tempfile
from pathlib import Path


def check_report(report_path: Path, shard: int, total: int) -> list[str]:
    if shard < 1 or total < 1 or shard > total:
        return [f"invalid shard assignment {shard}/{total}"]
    if not report_path.is_file():
        return [f"missing Playwright report: {report_path}"]
    try:
        data = json.loads(report_path.read_text(encoding="utf-8"))
    except (OSError, ValueError) as exc:
        return [f"unreadable Playwright report {report_path}: {exc}"]
    if not isinstance(data, dict):
        return ["Playwright report root must be a JSON object"]
    problems: list[str] = []
    config = data.get("config")
    shard_cfg = config.get("shard") if isinstance(config, dict) else None
    if not isinstance(shard_cfg, dict):
        problems.append("Playwright report lacks config.shard (suite ran unsharded)")
    else:
        actual_current = shard_cfg.get("current")
        actual_total = shard_cfg.get("total")
        if type(actual_current) is not int or type(actual_total) is not int:
            problems.append(f"Playwright config.shard has non-integer fields: {shard_cfg!r}")
        elif actual_current != shard or actual_total != total:
            problems.append(
                f"Playwright ran shard {actual_current}/{actual_total}, expected {shard}/{total}"
            )
    stats = data.get("stats")
    if not isinstance(stats, dict):
        problems.append("Playwright report lacks stats object")
    else:
        expected = stats.get("expected")
        unexpected = stats.get("unexpected")
        if type(expected) is not int or expected <= 0:
            problems.append(f"Playwright shard {shard}/{total} ran no passing tests (expected={expected!r})")
        if type(unexpected) is not int or unexpected != 0:
            problems.append(f"Playwright shard {shard}/{total} recorded failures (unexpected={unexpected!r})")
    return problems


def selftest() -> None:
    with tempfile.TemporaryDirectory() as folder:
        root = Path(folder)

        def write(name: str, payload: object) -> Path:
            path = root / name
            path.write_text(json.dumps(payload), encoding="utf-8")
            return path

        valid = write(
            "valid.json",
            {"config": {"shard": {"current": 2, "total": 3}}, "stats": {"expected": 12, "unexpected": 0}},
        )
        assert check_report(valid, 2, 3) == [], f"valid shard rejected: {check_report(valid, 2, 3)}"

        cases: list[tuple[str, Path, int, int, str]] = [
            ("missing report", root / "absent.json", 1, 3, "missing Playwright report"),
            (
                "unsharded run",
                write("unsharded.json", {"config": {"shard": None}, "stats": {"expected": 40, "unexpected": 0}}),
                1,
                3,
                "suite ran unsharded",
            ),
            (
                "wrong shard current",
                valid,
                1,
                3,
                "Playwright ran shard 2/3, expected 1/3",
            ),
            (
                "wrong shard total",
                write(
                    "wrong-total.json",
                    {"config": {"shard": {"current": 1, "total": 2}}, "stats": {"expected": 10, "unexpected": 0}},
                ),
                1,
                3,
                "Playwright ran shard 1/2, expected 1/3",
            ),
            (
                "empty shard",
                write(
                    "empty.json",
                    {"config": {"shard": {"current": 3, "total": 3}}, "stats": {"expected": 0, "unexpected": 0}},
                ),
                3,
                3,
                "ran no passing tests",
            ),
            (
                "failing shard",
                write(
                    "failing.json",
                    {"config": {"shard": {"current": 3, "total": 3}}, "stats": {"expected": 5, "unexpected": 1}},
                ),
                3,
                3,
                "recorded failures",
            ),
            (
                "boolean expected disguised as int",
                write(
                    "bool.json",
                    {"config": {"shard": {"current": 1, "total": 3}}, "stats": {"expected": True, "unexpected": 0}},
                ),
                1,
                3,
                "ran no passing tests",
            ),
        ]
        failures: list[str] = []
        for label, path, shard, total, needle in cases:
            problems = check_report(path, shard, total)
            if not any(needle in p for p in problems):
                failures.append(f"{label}: expected {needle!r}, got {problems!r}")
        if failures:
            sys.exit("check-web-e2e-shard-report selftest FAILED: " + "; ".join(failures))
    print(f"OK: check-web-e2e-shard-report selftest passed ({len(cases) + 1} cases)")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--report", type=Path)
    parser.add_argument("--shard", type=int)
    parser.add_argument("--total", type=int)
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args()
    if args.selftest:
        selftest()
        return
    if args.report is None or args.shard is None or args.total is None:
        parser.error("--report, --shard, and --total are required unless --selftest is passed")
    problems = check_report(args.report, args.shard, args.total)
    if problems:
        sys.exit("check-web-e2e-shard-report FAILED: " + "; ".join(problems))
    data = json.loads(args.report.read_text(encoding="utf-8"))
    print(
        f"OK: Playwright shard {args.shard}/{args.total} verified "
        f"(expected={data['stats']['expected']}, unexpected={data['stats']['unexpected']})"
    )


if __name__ == "__main__":
    main()
