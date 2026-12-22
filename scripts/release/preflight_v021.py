#!/usr/bin/env python3
"""Non-publishing release preflight validator for Kodera v0.2.x tags.

Validates:
- Working tree cleanliness (refuses dirty checkouts)
- Semver tag monotonicity against existing version tags (fail-closed if empty unless --allow-initial-tag)
- Explicit Android versionCode monotonicity against build.gradle.kts or explicit --candidate-version-code
- Parsed YAML workflow contracts for release-binaries.yml and publish-mobile-stores.yml

Never creates tags, releases, or network mutations.
"""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import re
import subprocess
import yaml


SEMVER_TAG_RE = re.compile(r"^v(\d+)\.(\d+)\.(\d+)$")
GRADLE_VERSION_CODE_RE = re.compile(r"\bversionCode\s*=\s*(\d+)\b")
ROOT = Path(__file__).resolve().parents[2]


def parse_semver_tag(tag: str) -> tuple[int, int, int]:
    match = SEMVER_TAG_RE.fullmatch(tag.strip())
    if not match:
        raise ValueError(f"Invalid semver release tag: {tag!r} (expected vMAJOR.MINOR.PATCH)")
    return (int(match.group(1)), int(match.group(2)), int(match.group(3)))


def validate_tag_monotonicity(
    candidate_tag: str,
    existing_tags: list[str],
    *,
    allow_initial_tag: bool = False,
) -> tuple[bool, str]:
    candidate = parse_semver_tag(candidate_tag)
    if candidate_tag in existing_tags:
        return False, f"Tag {candidate_tag} already exists; never move or reuse a release tag"
    parsed_existing = [
        (parse_semver_tag(raw), raw.strip())
        for raw in existing_tags
        if SEMVER_TAG_RE.fullmatch(raw.strip())
    ]
    if not parsed_existing:
        if allow_initial_tag:
            return True, f"Initial release tag {candidate_tag} permitted"
        return False, "No existing v* tags found (fetch tags first or pass --allow-initial-tag)"
    highest_ver, highest_tag = max(parsed_existing, key=lambda item: item[0])
    if candidate <= highest_ver:
        return (
            False,
            f"Candidate tag {candidate_tag} must be strictly greater than highest existing tag {highest_tag}",
        )
    return True, f"Tag {candidate_tag} is strictly greater than {highest_tag}"


def read_gradle_version_code(repo_root: Path = ROOT) -> int | None:
    gradle = repo_root / "apps" / "android" / "app" / "build.gradle.kts"
    if not gradle.is_file():
        return None
    match = GRADLE_VERSION_CODE_RE.search(gradle.read_text(encoding="utf-8"))
    return int(match.group(1)) if match else None


def validate_android_version_code(candidate_code: int, previous_code: int) -> tuple[bool, str]:
    if not isinstance(candidate_code, int) or candidate_code <= 0:
        return False, "Android versionCode must be a positive integer"
    if not isinstance(previous_code, int) or previous_code <= 0:
        return False, "Previous Android versionCode must be a positive integer"
    if candidate_code <= previous_code:
        return False, f"Android versionCode {candidate_code} must exceed previous {previous_code}"
    return True, f"Android versionCode {candidate_code} > {previous_code}"


def check_working_tree_clean(repo_root: Path = ROOT) -> tuple[bool, str]:
    porcelain = subprocess.check_output(
        ["git", "-C", str(repo_root), "status", "--porcelain"],
        text=True,
    ).strip()
    if porcelain:
        return False, "Working tree has uncommitted or untracked changes"
    return True, "Working tree is clean"


def _job_uses_release_env(job: object) -> bool:
    if not isinstance(job, dict):
        return False
    env = job.get("environment")
    if env == "release":
        return True
    return isinstance(env, dict) and env.get("name") == "release"


def check_release_workflow_contracts(repo_root: Path = ROOT) -> list[str]:
    issues: list[str] = []
    wf_dir = repo_root / ".github" / "workflows"

    rel_wf = wf_dir / "release-binaries.yml"
    if not rel_wf.is_file():
        issues.append("Missing .github/workflows/release-binaries.yml")
    else:
        doc = yaml.safe_load(rel_wf.read_text(encoding="utf-8")) or {}
        triggers = doc.get("on", doc.get(True, {}))
        push_cfg = triggers.get("push") if isinstance(triggers, dict) else None
        if (
            not isinstance(push_cfg, dict)
            or set(push_cfg.keys()) != {"tags"}
            or not push_cfg.get("tags")
        ):
            issues.append("release-binaries.yml push trigger must specify tags only (no branches or branches-ignore)")
        jobs = doc.get("jobs") or {}
        if not isinstance(jobs, dict) or not any(_job_uses_release_env(j) for j in jobs.values()):
            issues.append("release-binaries.yml must bind a job to environment: release")

    store_wf = wf_dir / "publish-mobile-stores.yml"
    if not store_wf.is_file():
        issues.append("Missing .github/workflows/publish-mobile-stores.yml")
    else:
        doc = yaml.safe_load(store_wf.read_text(encoding="utf-8")) or {}
        triggers = doc.get("on", doc.get(True, {}))
        if not isinstance(triggers, dict) or set(triggers.keys()) != {"workflow_dispatch"}:
            issues.append("publish-mobile-stores.yml must trigger on workflow_dispatch only")
        jobs = doc.get("jobs") or {}
        if not isinstance(jobs, dict) or not any(_job_uses_release_env(j) for j in jobs.values()):
            issues.append("publish-mobile-stores.yml must bind a job to environment: release")

    return issues


def collect_existing_tags(repo_root: Path = ROOT, *, offline: bool = False) -> list[str]:
    tags = set(
        subprocess.check_output(["git", "-C", str(repo_root), "tag", "--list", "v*"], text=True).splitlines()
    )
    if not offline:
        remote = subprocess.check_output(
            ["git", "-C", str(repo_root), "ls-remote", "--tags", "--refs", "origin", "v*"],
            text=True,
        )
        for line in remote.splitlines():
            parts = line.split("\t")
            if len(parts) == 2 and parts[1].startswith("refs/tags/"):
                tags.add(parts[1].removeprefix("refs/tags/"))
    return sorted(tags)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Non-publishing Kodera release preflight checker.")
    parser.add_argument("--tag", required=True, help="Candidate semver tag (e.g. v0.2.1)")
    parser.add_argument("--previous-version-code", type=int, required=True)
    parser.add_argument(
        "--candidate-version-code",
        type=int,
        default=None,
        help="Optional explicit candidate Android versionCode (defaults to value parsed from apps/android/app/build.gradle.kts)",
    )
    parser.add_argument("--allow-initial-tag", action="store_true")
    parser.add_argument("--allow-dirty", action="store_true", help="Skip working-tree cleanliness check")
    parser.add_argument("--offline", action="store_true", help="Check local tags only without git ls-remote")
    args = parser.parse_args(argv)

    clean_ok, clean_msg = (True, "cleanliness skipped") if args.allow_dirty else check_working_tree_clean(ROOT)
    tags = collect_existing_tags(ROOT, offline=args.offline)
    ok_tag, msg_tag = validate_tag_monotonicity(
        args.tag, tags, allow_initial_tag=args.allow_initial_tag
    )
    candidate_vc = (
        args.candidate_version_code
        if args.candidate_version_code is not None
        else read_gradle_version_code(ROOT)
    )
    if candidate_vc is None:
        ok_vc, msg_vc = False, "Unable to read candidate Android versionCode from build.gradle.kts"
    else:
        ok_vc, msg_vc = validate_android_version_code(candidate_vc, args.previous_version_code)
    wf_issues = check_release_workflow_contracts(ROOT)

    report = {
        "candidate_tag": args.tag,
        "working_tree_clean": clean_ok,
        "working_tree_message": clean_msg,
        "tag_monotonic": ok_tag,
        "tag_message": msg_tag,
        "android_version_code_ok": ok_vc,
        "android_version_code_message": msg_vc,
        "workflow_issues": wf_issues,
        "operator_checklist": [
            "Approve immutable main SHA",
            "Push tag into draft release (never reuse v0.2.0)",
            "Non-initiating reviewer approves environments/release",
            "Verify signatures, checksums, and expected target artifacts before publishing",
            "Align kodera.io download reference via pinned ops_sha",
        ],
    }
    print(json.dumps(report, indent=2))
    return 0 if (clean_ok and ok_tag and ok_vc and not wf_issues) else 1


if __name__ == "__main__":
    raise SystemExit(main())
