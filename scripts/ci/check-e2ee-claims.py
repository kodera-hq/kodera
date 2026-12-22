#!/usr/bin/env python3
"""Report-mode E2EE wording inventory across client locale catalogues.

Lists occurrences of end-to-end encryption wording in iOS, Android, and Web localization files
so product copy stays aligned with ADR F6-bis once formally adopted.
Exits 0 in report mode (default); pass --fail-on-findings after F6-bis allowlist is ratified.
"""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import re


ROOT = Path(__file__).resolve().parents[2]
E2EE_RE = re.compile(
    r"\b(?:end[\s\-\u2011]to[\s\-\u2011]end|e2ee?|bout[\s\-\u2011]en[\s\-\u2011]bout)\b",
    re.IGNORECASE,
)
TARGETS = (
    "apps/ios/App/Resources/Localizable.xcstrings",
    "apps/android/app/src/main/res",
    "apps/web/src/i18n",
)


def _iter_target_files(repo_root: Path) -> tuple[list[Path], list[str]]:
    files: list[Path] = []
    missing: list[str] = []
    for rel in TARGETS:
        path = repo_root / rel
        if path.is_file():
            files.append(path)
        elif path.is_dir():
            files.extend(sorted(p for p in path.rglob("*") if p.is_file()))
        else:
            missing.append(rel)
    return files, missing


def scan_e2ee_claims(repo_root: Path = ROOT) -> dict[str, object]:
    files, missing = _iter_target_files(repo_root)
    findings: list[dict[str, object]] = []
    for file_path in files:
        if file_path.suffix.lower() not in {".xcstrings", ".xml", ".json", ".ts", ".tsx"}:
            continue
        try:
            lines = file_path.read_text(encoding="utf-8").splitlines()
        except UnicodeDecodeError:
            continue
        for lineno, line in enumerate(lines, 1):
            for match in E2EE_RE.finditer(line):
                findings.append(
                    {
                        "file": file_path.relative_to(repo_root).as_posix(),
                        "line": lineno,
                        "match": match.group(0),
                    }
                )
    return {"count": len(findings), "missing_targets": missing, "findings": findings}


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Inventory E2EE wording across client locales.")
    parser.add_argument("--fail-on-findings", action="store_true")
    args = parser.parse_args(argv)
    report = scan_e2ee_claims(ROOT)
    print(json.dumps(report, indent=2))
    if args.fail_on_findings and (report["count"] or report["missing_targets"]):
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
