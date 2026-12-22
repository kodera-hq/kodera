"""Contract tests proving dev scripts, tests, and .env files cannot ship in server images."""

from __future__ import annotations

import re
from pathlib import Path

SERVER_ROOT = Path(__file__).resolve().parents[1]
DOCKERIGNORE = SERVER_ROOT / ".dockerignore"


def _effective_rules() -> list[str]:
    return [
        line.strip()
        for line in DOCKERIGNORE.read_text(encoding="utf-8").splitlines()
        if line.strip() and not line.strip().startswith("#")
    ]


def _normalize_pattern(pattern: str) -> str:
    return pattern.lstrip("/").rstrip("/")


def _pattern_to_regex(pattern: str) -> re.Pattern[str]:
    norm = _normalize_pattern(pattern)
    parts: list[str] = []
    i = 0
    while i < len(norm):
        if norm[i : i + 2] == "**":
            parts.append(".*")
            i += 2
            if i < len(norm) and norm[i] == "/":
                parts.append("/?")
                i += 1
        elif norm[i] == "*":
            parts.append("[^/]*")
            i += 1
        elif norm[i] == "?":
            parts.append("[^/]")
            i += 1
        else:
            parts.append(re.escape(norm[i]))
            i += 1
    return re.compile("^" + "".join(parts) + "$")


def _docker_pattern_matches(pattern: str, rel_path: str) -> bool:
    norm = _normalize_pattern(pattern)
    if norm == "**":
        return True
    regex = _pattern_to_regex(norm)
    # Docker matches either the path itself or any ancestor directory of the path.
    segments = rel_path.lstrip("/").split("/")
    for idx in range(1, len(segments) + 1):
        candidate = "/".join(segments[:idx])
        if regex.match(candidate):
            return True
    return False


def _is_ignored(rules: list[str], rel_path: str) -> bool:
    ignored = False
    for rule in rules:
        if rule.startswith("!"):
            if _docker_pattern_matches(rule[1:], rel_path):
                ignored = False
        elif _docker_pattern_matches(rule, rel_path):
            ignored = True
    return ignored


def test_dockerignore_is_default_deny_and_excludes_dev_tests_and_env() -> None:
    rules = _effective_rules()
    assert rules, ".dockerignore must not be empty"
    assert _normalize_pattern(rules[0]) == "**", ".dockerignore must begin with default-deny '**'"

    allowed = [_normalize_pattern(r[1:]) for r in rules if r.startswith("!")]
    broad_negations = {"**", "*", "**/*"}
    for entry in allowed:
        assert entry not in broad_negations, (
            f"production .dockerignore must not include broad negation !{entry}"
        )

    for sensitive_path in (
        "dev/log_probe.py",
        "apps/core/dev/probe.py",
        "tests/test_dockerignore_contract.py",
        "apps/outbox/tests/test_x.py",
        ".env",
        ".env.production",
        "config/.env",
        ".git/config",
        "config/settings/test.py",
        "config/settings/e2e.py",
        "config/settings/e2e_operator.py",
    ):
        assert _is_ignored(rules, sensitive_path), (
            f"production .dockerignore must effectively ignore {sensitive_path!r}"
        )

    # Sanity check: production entrypoint remains admitted.
    assert not _is_ignored(rules, "manage.py")
