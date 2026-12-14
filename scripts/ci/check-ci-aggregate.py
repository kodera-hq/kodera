#!/usr/bin/env python3
"""Refuse a CI wiring in which a job can fail without turning `ci-ok` red.

Branch protection requires `ci-ok` alone (with the security workflow), so a
job outside its `needs`, a `ci-ok` that does not run after a failure, or an
area workflow that also triggers on its own (and so is never aggregated) would
let a red job merge. This reads the workflows as YAML, never as text.

    python3 scripts/ci/check-ci-aggregate.py [--root DIR]
    python3 scripts/ci/check-ci-aggregate.py --selftest
"""

from __future__ import annotations

import argparse
import copy
import json
import os
import shlex
import subprocess
import sys
import tempfile
from functools import lru_cache
from pathlib import Path

import yaml

ROOT = Path(__file__).resolve().parents[2]
WORKFLOWS = ".github/workflows"
ORCHESTRATOR = "ci.yml"
AGGREGATE = "ci-ok"
# The plan's outputs must match these areas (scripts/ci/ci-plan.py AREAS).
JOB_SELECTORS = {
    "server": "server",
    "web": "web",
    "rust-desktop": "rust",
    "native-crypto-bridge": "rust",
    "wasm-browser-check": "rust",
    "ios": "ios",
    "android": "android",
}
AREAS = set(JOB_SELECTORS.values())
JOB_WORKFLOWS = {
    "server": "ci-server.yml",
    "web": "ci-web.yml",
    "rust-desktop": "ci-rust-desktop.yml",
    "native-crypto-bridge": "ci-native-crypto-bridge.yml",
    "ios": "ci-ios.yml",
    "android": "ci-android.yml",
}


@lru_cache(maxsize=32)
def judge_problems(script: str) -> tuple[str, ...]:
    """Run the committed shell judge against success and refusal evidence, not text tokens."""
    try:
        tokens = shlex.split(script)
        if tokens[:5] != ["echo", "$RESULTS", "|", "python3", "-c"] or len(tokens) != 6:
            return ("ci-ok must execute its Python results judge directly",)
        compile(tokens[5], "<ci-ok>", "exec")
    except (ValueError, SyntaxError):
        return ("ci-ok results judge is malformed",)
    base = {"plan": {"result": "success", "outputs": dict.fromkeys(AREAS, "true")}}
    base.update({name: {"result": "success"} for name in JOB_SELECTORS})
    cases = [("all selected jobs succeeded", base, True)]
    skipped = copy.deepcopy(base)
    skipped["plan"]["outputs"] = dict.fromkeys(AREAS, "false")
    for name in JOB_SELECTORS:
        skipped[name]["result"] = "skipped"
    cases.append(("all skips were planned", skipped, True))
    for area in sorted(AREAS):
        mixed = copy.deepcopy(base)
        mixed["plan"]["outputs"][area] = "false"
        for name, selector in JOB_SELECTORS.items():
            if selector == area:
                mixed[name]["result"] = "skipped"
        cases.append((f"planned {area} skip", mixed, True))
        for value in (None, "", "TRUE", True, "yes"):
            invalid = copy.deepcopy(base)
            if value is None:
                invalid["plan"]["outputs"].pop(area)
            else:
                invalid["plan"]["outputs"][area] = value
            cases.append((f"invalid {area} selector {value!r}", invalid, False))
    for name in ["plan", *JOB_SELECTORS]:
        missing = copy.deepcopy(base)
        missing.pop(name)
        cases.append((f"missing job {name}", missing, False))
        for result in ("skipped", "failure", "cancelled", ""):
            invalid = copy.deepcopy(base)
            invalid[name]["result"] = result
            cases.append((f"selected {name} returned {result!r}", invalid, False))
        missing_result = copy.deepcopy(base)
        missing_result[name].pop("result")
        cases.append((f"missing {name} result", missing_result, False))
    no_outputs = copy.deepcopy(base)
    no_outputs["plan"].pop("outputs")
    cases.append(("missing plan outputs", no_outputs, False))
    # A false selector admits only success or skipped, never failure/cancellation.
    for name in JOB_SELECTORS:
        for result in ("failure", "cancelled"):
            invalid = copy.deepcopy(skipped)
            invalid[name]["result"] = result
            cases.append((f"unselected {name} returned {result}", invalid, False))
    problems = []
    for label, needs, accepted in cases:
        try:
            result = subprocess.run(  # noqa: S603 - exercise the repository judge
                ["/bin/bash", "-e", "-o", "pipefail", "-c", script],
                env={"PATH": os.defpath, "RESULTS": json.dumps(needs)},
                capture_output=True,
                text=True,
                timeout=5,
                check=False,
            )
        except subprocess.TimeoutExpired:
            problems.append(f"ci-ok judge timed out: {label}")
            continue
        if (result.returncode == 0) != accepted:
            problems.append(
                f"ci-ok judge {'refused valid' if accepted else 'accepted invalid'} evidence: {label}"
            )
    return tuple(problems)


def triggers(doc: dict) -> dict:
    # PyYAML reads the bare key `on` as the boolean True.
    value = doc.get("on", doc.get(True))
    if isinstance(value, str):
        return {value: None}
    if isinstance(value, list):
        return dict.fromkeys(value)
    return value or {}


def bash_defaults(scope: object) -> bool:
    if not isinstance(scope, dict):
        return False
    defaults = scope.get("defaults") or {}
    if not isinstance(defaults, dict):
        return False
    run_defaults = defaults.get("run") or {}
    return isinstance(run_defaults, dict) and run_defaults.get("shell", "bash") == "bash"


def runs_with_bash(step: dict, job: dict, workflow: dict) -> bool:
    # A proof must execute, without a startup file or shell options supplied by any enclosing scope.
    for scope in (workflow, job, step):
        env = scope.get("env") or {}
        if (
            not isinstance(env, dict)
            or "BASH_ENV" in env
            or "ENV" in env
            or "SHELLOPTS" in env
            or "BASHOPTS" in env
        ):
            return False
    return bash_defaults(workflow) and bash_defaults(job) and step.get("shell", "bash") == "bash"


def check(orchestrator: dict, area_docs: dict[str, dict], root: Path = ROOT) -> list[str]:
    problems: list[str] = []
    for filename, workflow in {ORCHESTRATOR: orchestrator, **area_docs}.items():
        if not bash_defaults(workflow):
            problems.append(f"{filename} workflow defaults.run.shell must be bash")
        for name, job in (workflow.get("jobs") or {}).items():
            if not bash_defaults(job):
                problems.append(f"{filename} job {name} defaults.run.shell must be bash")
    jobs: dict = orchestrator.get("jobs") or {}
    ok = jobs.get(AGGREGATE)
    if ok is None:
        return [f"`{AGGREGATE}` job is missing from {ORCHESTRATOR}"]
    if str(ok.get("if", "")).replace(" ", "") not in ("always()", "${{always()}}"):
        problems.append(f"`{AGGREGATE}` must run `if: always()`, or a failure upstream skips it")
    needs = ok.get("needs") or []
    needs = [needs] if isinstance(needs, str) else list(needs)
    for name in jobs:
        if name != AGGREGATE and name not in needs:
            problems.append(f"job `{name}` is not in `{AGGREGATE}` needs")
    steps = ok.get("steps") or []
    script = "\n".join(str(step.get("run", "")) for step in steps)
    problems.extend(judge_problems(script))
    if any("run" in step and not runs_with_bash(step, ok, orchestrator) for step in steps):
        problems.append("ci-ok results judge requires bash without a startup environment")
    expected_jobs = {"plan", *JOB_SELECTORS}
    if set(jobs) - {AGGREGATE} != expected_jobs or set(needs) != expected_jobs:
        problems.append("ci-ok jobs and needs must include plan and every expected selected job")
    for name, selector in JOB_SELECTORS.items():
        job = jobs.get(name) or {}
        condition = str(job.get("if", "")).strip().removeprefix("${{").removesuffix("}}").strip()
        if condition != f"needs.plan.outputs.{selector} == 'true'" or job.get("needs") not in (
            "plan",
            ["plan"],
        ):
            problems.append(f"job `{name}` must use its `{selector}` plan selector and need plan")
    for name, filename in JOB_WORKFLOWS.items():
        target = f"./{WORKFLOWS}/{filename}"
        if (jobs.get(name) or {}).get("uses") != target:
            problems.append(f"job `{name}` must call exactly {target}")
    if any("if" in step or step.get("continue-on-error", False) is not False for step in steps):
        problems.append("ci-ok results judge must be mandatory")
    if "toJSON(needs)" not in str((steps[0] if steps else {}).get("env", {})):
        problems.append(f"`{AGGREGATE}` does not read the results of its needs")
    pull_request = triggers(orchestrator).get("pull_request") or {}
    if "synchronize" not in (pull_request.get("types") or []):
        problems.append(f"{ORCHESTRATOR} must run on every push to a pull request")

    for event in ("labeled", "unlabeled"):
        if event not in (pull_request.get("types") or []):
            problems.append(f"{ORCHESTRATOR} must rerun label-sensitive gates on {event}")

    plan = jobs.get("plan") or {}
    if any(
        "run" in step and not runs_with_bash(step, plan, orchestrator)
        for step in plan.get("steps", [])
    ):
        problems.append("plan proofs require bash without a startup environment")
    native_proofs = [
        "python3 scripts/ci/check-native-packaging.selftest.py",
        '"$RUNNER_TEMP/ci-tools/bin/python" scripts/ci/check-native-packaging-workflow.py --selftest',
        '"$RUNNER_TEMP/ci-tools/bin/python" scripts/ci/check-native-packaging-workflow.py',
    ]
    if not any(
        set(step) - {"shell"} == {"name", "run"}
        and [line.strip() for line in str(step.get("run", "")).splitlines() if line.strip()]
        == native_proofs
        for step in plan.get("steps", [])
    ):
        problems.append("native packaging and workflow refusal proofs must be mandatory in plan")
    license_proofs = [
        "python3 scripts/ci/check-licenses.py --selftest",
        "python3 scripts/ci/check-licenses.py",
    ]
    if not any(
        set(step) - {"shell"} == {"name", "run"}
        and [line.strip() for line in str(step.get("run", "")).splitlines() if line.strip()]
        == license_proofs
        for step in plan.get("steps", [])
    ):
        problems.append("external npm dependency licence gate must be mandatory in plan")
    plan_outputs = plan.get("outputs") or {}
    outputs = set(plan_outputs)
    if outputs != AREAS:
        problems.append(f"plan outputs {sorted(outputs)} differ from the areas {sorted(AREAS)}")

    for area in sorted(AREAS):
        expression = "${{ steps.plan.outputs." + area + " }}"
        if plan_outputs.get(area) != expression:
            problems.append(f"plan output `{area}` must be exactly {expression}")

    called: set[str] = set()
    for name, job in jobs.items():
        uses = job.get("uses")
        if uses is None:
            continue
        target = str(uses).removeprefix(f"./{WORKFLOWS}/")
        called.add(target)
        if target not in area_docs:
            problems.append(f"job `{name}` calls {uses}, which does not exist")
        condition = str(job.get("if", ""))
        if "needs.plan.outputs." not in condition:
            problems.append(f"job `{name}` is not gated by the plan")
    for filename, doc in sorted(area_docs.items()):
        if filename not in called:
            problems.append(f"{filename} is a CI area that {ORCHESTRATOR} never calls")
        on = triggers(doc)
        if set(on) != {"workflow_call"}:
            problems.append(
                f"{filename} must trigger only on workflow_call (has {sorted(map(str, on))}): "
                "run on its own, it is never aggregated"
            )
    server_workflow = area_docs.get("ci-server.yml") or {}
    server_jobs = server_workflow.get("jobs") or {}
    http_job = server_jobs.get("http-image-acceptance")
    if not isinstance(http_job, dict):
        problems.append("server HTTP image acceptance job is missing")
    else:
        if "if" in http_job or http_job.get("continue-on-error", False) is not False:
            problems.append("server HTTP image acceptance must be mandatory")
        required = [
            "uv run python dev/accept_production_http.py",
            "uv run python dev/accept_bootstrap_http.py",
            "uv run python dev/accept_enterprise_http.py",
        ]
        if not any(
            runs_with_bash(step, http_job, server_workflow)
            and step.get("working-directory") == "apps/server"
            and "if" not in step
            and step.get("continue-on-error", False) is False
            and [line.strip() for line in str(step.get("run", "")).splitlines() if line.strip()]
            == required
            for step in http_job.get("steps", [])
        ):
            problems.append("server HTTP image acceptance must run all three unmasked proofs")
    exchange_job = server_jobs.get("exchange-live")
    if not isinstance(exchange_job, dict):
        problems.append("Matrix Session Exchange live proofs job is missing")
    else:
        if "if" in exchange_job or exchange_job.get("continue-on-error", False) is not False:
            problems.append("Matrix Session Exchange live proofs job must be mandatory")
        if "needs" in exchange_job:
            problems.append("Matrix Session Exchange live proofs job must have no prerequisites")
        required_exchange = ['uv run --locked python -m dev.exchange_live.run --compose "docker compose"']
        if not any(
            runs_with_bash(step, exchange_job, server_workflow)
            and step.get("working-directory") == "apps/server"
            and "if" not in step
            and step.get("continue-on-error", False) is False
            and [line.strip() for line in str(step.get("run", "")).splitlines() if line.strip()]
            == required_exchange
            for step in exchange_job.get("steps", [])
        ):
            problems.append("Matrix Session Exchange live proofs job must run the unmasked live harness")
    server_unit = server_jobs.get("server-static-and-unit")
    if not isinstance(server_unit, dict):
        problems.append("server-static-and-unit job is missing")
    else:
        if "if" in server_unit or server_unit.get("continue-on-error", False) is not False:
            problems.append("server-static-and-unit must be mandatory")
        if "needs" in server_unit:
            problems.append("server-static-and-unit must have no prerequisites")
        ee_ruff_line = (
            'env -i PATH="$PATH" HOME="$HOME" DATABASE_URL="$DATABASE_URL"'
            ' DJANGO_SECRET_KEY="$DJANGO_SECRET_KEY" uv run ruff check --config ../../ee/ruff.toml ../../ee'
        )
        ee_mypy_line = (
            'env -i PATH="$PATH" HOME="$HOME" DATABASE_URL="$DATABASE_URL"'
            ' DJANGO_SECRET_KEY="$DJANGO_SECRET_KEY" PYTHONPATH=".:../.." uv run mypy ../../ee'
        )
        ee_pytest_line = (
            'env -i PATH="$PATH" HOME="$HOME" DATABASE_URL="$DATABASE_URL"'
            ' DJANGO_SECRET_KEY="$DJANGO_SECRET_KEY" PYTHONPATH=".:../.." uv run pytest'
            " -c ../../ee/pytest.ini ../../ee/tests ../../ee/billing/tests"
        )
        required_static_gate_lines = [
            'env -i PATH="$PATH" HOME="$HOME" DATABASE_URL="$DATABASE_URL"'
            ' DJANGO_SECRET_KEY="$DJANGO_SECRET_KEY" uv run ruff check .',
            'env -i PATH="$PATH" HOME="$HOME" DATABASE_URL="$DATABASE_URL"'
            ' DJANGO_SECRET_KEY="$DJANGO_SECRET_KEY" uv run mypy .',
            ee_ruff_line,
            ee_mypy_line,
            "uv run bash scripts/ci/check-authz-matrix.selftest.sh",
            'env -i PATH="$PATH" HOME="$HOME" DATABASE_URL="$DATABASE_URL"'
            ' DJANGO_SECRET_KEY="$DJANGO_SECRET_KEY" uv run python scripts/ci/check-authz-matrix.py',
            "uv run bash scripts/ci/check-migrations-complete.selftest.sh",
            'env -i PATH="$PATH" HOME="$HOME" DATABASE_URL="$DATABASE_URL"'
            ' DJANGO_SECRET_KEY="$DJANGO_SECRET_KEY" uv run python scripts/ci/check-migrations-complete.py --settings config.settings.job_queue',
            "uv run bash scripts/ci/check-realm-topology.selftest.sh",
            'env -i PATH="$PATH" HOME="$HOME" DATABASE_URL="$DATABASE_URL"'
            ' DJANGO_SECRET_KEY="$DJANGO_SECRET_KEY" uv run python scripts/ci/check-realm-topology.py --root .',
            "uv run bash scripts/ci/check-docs-index.selftest.sh",
            'env -i PATH="$PATH" HOME="$HOME" DATABASE_URL="$DATABASE_URL"'
            ' DJANGO_SECRET_KEY="$DJANGO_SECRET_KEY" uv run python scripts/ci/check-docs-index.py',
            "uv run bash scripts/ci/check-alert-parity.selftest.sh",
            'env -i PATH="$PATH" HOME="$HOME" DATABASE_URL="$DATABASE_URL"'
            ' DJANGO_SECRET_KEY="$DJANGO_SECRET_KEY" uv run python scripts/ci/check-alert-parity.py .',
            "bash scripts/ci/check-adr-status.selftest.sh",
            'env -i PATH="$PATH" HOME="$HOME" GITHUB_REF_NAME="main" DATABASE_URL="$DATABASE_URL"'
            ' DJANGO_SECRET_KEY="$DJANGO_SECRET_KEY" uv run python scripts/ci/check-adr-status.py .',
            "bash scripts/ci/check-uv-lock.selftest.sh",
            "bash scripts/ci/check-uv-lock.sh .",
            "uv run bash scripts/ci/check-image-dependencies.selftest.sh",
            "bash scripts/ci/check-image-dependencies.sh .",
        ]
        unit_steps = [
            [line.strip() for line in str(step.get("run", "")).splitlines() if line.strip()]
            for step in server_unit.get("steps", [])
            if runs_with_bash(step, server_unit, server_workflow)
            and step.get("working-directory") == "apps/server"
            and "if" not in step
            and step.get("continue-on-error", False) is False
        ]
        unit_lines = [line for step_lines in unit_steps for line in step_lines]
        if ee_ruff_line not in unit_lines:
            problems.append("server-static-and-unit must run unmasked ruff check across ee/")
        if ee_mypy_line not in unit_lines:
            problems.append("server-static-and-unit must run unmasked mypy across ee/")
        if required_static_gate_lines not in unit_steps:
            problems.append("server-static-and-unit must run exact unmasked static and policy gates")
        if [ee_pytest_line] not in unit_steps:
            problems.append("server-static-and-unit must run unmasked pytest across ee/")
    server_shards = server_jobs.get("server-unit-shards")
    if not isinstance(server_shards, dict):
        problems.append("server-unit-shards job is missing")
    else:
        if "if" in server_shards or server_shards.get("continue-on-error", False) is not False:
            problems.append("server-unit-shards must be mandatory")
        if "needs" in server_shards:
            problems.append("server-unit-shards must have no prerequisites")
        strategy = server_shards.get("strategy") or {}
        matrix_obj = strategy.get("matrix")
        if (
            strategy.get("fail-fast") is not False
            or not isinstance(matrix_obj, dict)
            or set(matrix_obj) != {"shard"}
            or matrix_obj.get("shard") != [0, 1, 2, 3]
        ):
            problems.append(
                "server-unit-shards must run fail-fast: false across exact matrix shards [0, 1, 2, 3] without include/exclude"
            )
        shard_steps = [
            [line.strip() for line in str(step.get("run", "")).splitlines() if line.strip()]
            for step in server_shards.get("steps", [])
            if runs_with_bash(step, server_shards, server_workflow)
            and step.get("working-directory") == "apps/server"
            and "if" not in step
            and step.get("continue-on-error", False) is False
        ]
        required_shard_lines = [
            "uv run python scripts/ci/select_pytest_shard.py --selftest",
            "mapfile -t SHARD_TARGETS < <(uv run python scripts/ci/select_pytest_shard.py"
            ' --shard "${{ matrix.shard }}" --total 4)',
            '[ "${#SHARD_TARGETS[@]}" -gt 0 ]',
            'env -i PATH="$PATH" HOME="$HOME" DATABASE_URL="$DATABASE_URL"'
            ' DJANGO_SECRET_KEY="$DJANGO_SECRET_KEY" uv run pytest "${SHARD_TARGETS[@]}"',
        ]
        if required_shard_lines not in shard_steps:
            problems.append(
                "server-unit-shards must run unmasked shard selftest, exact 4-shard mapfile selection, and pytest"
            )
    rust_workflow = area_docs.get("ci-rust-desktop.yml") or {}
    rust_job = (rust_workflow.get("jobs") or {}).get("rust-and-desktop")
    if not isinstance(rust_job, dict):
        problems.append("rust-and-desktop job is missing")
    else:
        if "if" in rust_job or rust_job.get("continue-on-error", False) is not False:
            problems.append("rust-and-desktop must be mandatory")
        if "needs" in rust_job:
            problems.append("rust-and-desktop must have no prerequisites")
        rust_steps = [
            [line.strip() for line in str(step.get("run", "")).splitlines() if line.strip()]
            for step in rust_job.get("steps", [])
            if runs_with_bash(step, rust_job, rust_workflow)
            and "working-directory" not in step
            and "if" not in step
            and step.get("continue-on-error", False) is False
        ]
        required_rust_advisory_lines = [
            "python3 security/backports/glib-0.18.5/verify.py --selftest",
            "python3 scripts/ci/qualify-glib-iterator.py --selftest",
            "python3 scripts/ci/check-cargo-advisories.py --selftest",
            "python3 scripts/ci/check-cargo-advisories.py",
        ]
        if required_rust_advisory_lines not in rust_steps:
            problems.append(
                "rust-and-desktop must run unmasked Cargo.lock advisory gate and selftest"
            )
    coldstart = server_jobs.get("community-coldstart")
    if not isinstance(coldstart, dict):
        problems.append("Community cold-start acceptance job is missing")
    else:
        if "if" in coldstart or coldstart.get("continue-on-error", False) is not False:
            problems.append("Community cold-start acceptance must be mandatory")
        required = {
            "uv run --no-project --python 3.12 python -m unittest discover -s deploy/community -p test_coldstart_acceptance.py",
            "uv run --no-project --python 3.12 python deploy/community/accept_coldstart.py",
        }
        admitted = {
            step.get("run")
            for step in coldstart.get("steps", [])
            if "if" not in step
            and step.get("continue-on-error", False) is False
            and runs_with_bash(step, coldstart, server_workflow)
        }
        if not required <= admitted:
            problems.append(
                "Community cold-start acceptance requires both unmasked controller proofs"
            )
    if isinstance(coldstart, dict):
        suites = sorted(path.name for path in (root / "deploy/community").glob("test_*.py"))
        if not suites:
            problems.append("Community regression discovery found no test_*.py suites")
        admitted = {
            step.get("run")
            for step in coldstart.get("steps", [])
            if "if" not in step
            and step.get("continue-on-error", False) is False
            and step.get("working-directory", ".") == "."
            and runs_with_bash(step, coldstart, server_workflow)
        }
        for suite in suites:
            commands = {
                f"{python} -m unittest discover -s deploy/community -p {suite}"
                for python in (
                    "apps/server/.venv/bin/python",
                    "uv run --no-project --python 3.12 python",
                )
            }
            if not commands & admitted:
                problems.append(f"Community regression discovery requires unmasked suite {suite}")
    web_workflow = area_docs.get("ci-web.yml") or {}
    web_jobs = web_workflow.get("jobs") or {}
    web_e2e = web_jobs.get("web-e2e")
    if not isinstance(web_e2e, dict):
        problems.append("web-e2e job is missing")
    else:
        if "if" in web_e2e or web_e2e.get("continue-on-error", False) is not False:
            problems.append("web-e2e must be mandatory")
        if web_e2e.get("needs") not in ("web", ["web"]):
            problems.append("web-e2e must depend directly on web")
        strategy = web_e2e.get("strategy") or {}
        matrix_obj = strategy.get("matrix")
        if (
            strategy.get("fail-fast") is not False
            or not isinstance(matrix_obj, dict)
            or set(matrix_obj) != {"shard"}
            or matrix_obj.get("shard") != [1, 2, 3]
        ):
            problems.append(
                "web-e2e must run fail-fast: false across exact matrix shards [1, 2, 3] without include/exclude"
            )
        e2e_steps = [
            [line.strip() for line in str(step.get("run", "")).splitlines() if line.strip()]
            for step in web_e2e.get("steps", [])
            if runs_with_bash(step, web_e2e, web_workflow)
            and step.get("working-directory") == "apps/web"
            and "if" not in step
            and step.get("continue-on-error", False) is False
        ]
        required_e2e_lines = [
            "rm -f e2e-report/report.json",
            "KODERA_SKIP_PRECOMPRESS=1 npm run test:e2e -- --shard=${{ matrix.shard }}/3",
            "python3 ../../scripts/ci/check-web-e2e-shard-report.py --selftest",
            'python3 ../../scripts/ci/check-web-e2e-shard-report.py --report e2e-report/report.json --shard "${{ matrix.shard }}" --total 3',
        ]
        if required_e2e_lines not in e2e_steps:
            problems.append(
                "web-e2e must run unmasked 3-shard Playwright suite with fresh shard-report verification"
            )
    web_layout = web_jobs.get("web-layout")
    if not isinstance(web_layout, dict):
        problems.append("web-layout job is missing")
    else:
        if "if" in web_layout or web_layout.get("continue-on-error", False) is not False:
            problems.append("web-layout must be mandatory")
        if web_layout.get("needs") not in ("web", ["web"]):
            problems.append("web-layout must depend directly on web to stay parallel with web-e2e")
        layout_steps = [
            [line.strip() for line in str(step.get("run", "")).splitlines() if line.strip()]
            for step in web_layout.get("steps", [])
            if runs_with_bash(step, web_layout, web_workflow)
            and step.get("working-directory") == "apps/web"
            and "if" not in step
            and step.get("continue-on-error", False) is False
        ]
        if ["npm run test:layout"] not in layout_steps:
            problems.append("web-layout must run unmasked call-stage layout Playwright suite")
    required_native_token_cmd = [
        "python3 scripts/ci/check-native-tokens.py --selftest && python3 scripts/ci/check-native-tokens.py"
    ]
    for workflow_name, job_name in (("ci-ios.yml", "ios-checks"), ("ci-android.yml", "android-checks")):
        mobile_workflow = area_docs.get(workflow_name) or {}
        mobile_job = (mobile_workflow.get("jobs") or {}).get(job_name)
        if not isinstance(mobile_job, dict):
            problems.append(f"{workflow_name} job `{job_name}` is missing")
            continue
        if "if" in mobile_job or mobile_job.get("continue-on-error", False) is not False:
            problems.append(f"{workflow_name} job `{job_name}` must be mandatory")
        token_steps = [
            [line.strip() for line in str(step.get("run", "")).splitlines() if line.strip()]
            for step in mobile_job.get("steps", [])
            if runs_with_bash(step, mobile_job, mobile_workflow)
            and "working-directory" not in step
            and "if" not in step
            and step.get("continue-on-error", False) is False
        ]
        if required_native_token_cmd not in token_steps:
            problems.append(f"{workflow_name} job `{job_name}` must run unmasked check-native-tokens.py")
    return problems


def load(root: Path) -> tuple[dict, dict[str, dict]]:
    folder = root / WORKFLOWS
    orchestrator = yaml.safe_load((folder / ORCHESTRATOR).read_text())
    areas = {p.name: yaml.safe_load(p.read_text()) for p in sorted(folder.glob("ci-*.yml"))}
    if not areas:
        sys.exit(f"check-ci-aggregate: no {WORKFLOWS}/ci-*.yml found: could not look")
    return orchestrator, areas


def selftest(root: Path) -> None:
    base_orch, base_areas = load(root)
    if check(base_orch, base_areas, root):
        sys.exit("check-ci-aggregate selftest: the unmodified tree must pass first")

    nullable = copy.deepcopy(base_orch)
    nullable["defaults"] = None
    nullable["jobs"][AGGREGATE]["defaults"] = {"run": None}
    nullable["env"] = None
    if check(nullable, base_areas, root):
        sys.exit("check-ci-aggregate selftest: null defaults and env must use bash defaults")

    def drop_need(o, a):
        o["jobs"][AGGREGATE]["needs"].remove("web")

    def drop_always(o, a):
        o["jobs"][AGGREGATE].pop("if")

    def add_job(o, a):
        o["jobs"]["extra"] = {"runs-on": "ubuntu-latest", "steps": []}

    def area_push(o, a):
        a["ci-web.yml"]["on"] = {"workflow_call": None, "pull_request": None}
        a["ci-web.yml"].pop(True, None)

    def uncalled(o, a):
        o["jobs"].pop("ios")
        o["jobs"][AGGREGATE]["needs"].remove("ios")

    def missing_target(o, a):
        o["jobs"]["web"]["uses"] = "./.github/workflows/ci-webz.yml"

    def ungated(o, a):
        o["jobs"]["server"].pop("if")

    def lax_judge(o, a):
        o["jobs"][AGGREGATE]["steps"][0]["run"] = "echo ok"

    def wrong_selector(o, a):
        o["jobs"]["web"]["if"] = "needs.plan.outputs.server == 'true'"

    def missing_wasm(o, a):
        o["jobs"].pop("wasm-browser-check")
        o["jobs"][AGGREGATE]["needs"].remove("wasm-browser-check")

    def missing_native_bridge(o, a):
        o["jobs"].pop("native-crypto-bridge")
        o["jobs"][AGGREGATE]["needs"].remove("native-crypto-bridge")

    def crosswired_native_bridge(o, a):
        o["jobs"]["native-crypto-bridge"]["if"] = "needs.plan.outputs.ios == 'true'"

    def wrong_native_workflow(o, a):
        o["jobs"]["native-crypto-bridge"]["uses"] = "./.github/workflows/ci-rust-desktop.yml"

    def permissive_judge(o, a):
        o["jobs"][AGGREGATE]["steps"][0]["run"] = """echo "$RESULTS" | python3 -c '
import json, sys
needs = json.load(sys.stdin)
sys.exit(0 if all(job.get("result") in ("success", "skipped") for job in needs.values()) else 1)
'"""

    def plan_output(o, a):
        o["jobs"]["plan"]["outputs"].pop("rust")

    def crosswired_output(o, a):
        o["jobs"]["plan"]["outputs"]["web"] = "${{ steps.plan.outputs.server }}"

    def wrong_output_step(o, a):
        o["jobs"]["plan"]["outputs"]["web"] = "${{ steps.other.outputs.web }}"

    def swapped_workflows(o, a):
        o["jobs"]["web"]["uses"], o["jobs"]["server"]["uses"] = (
            o["jobs"]["server"]["uses"],
            o["jobs"]["web"]["uses"],
        )

    def no_sync(o, a):
        triggers(o)["pull_request"]["types"] = ["opened"]

    def no_label(o, a):
        triggers(o)["pull_request"]["types"].remove("labeled")

    def no_unlabel(o, a):
        triggers(o)["pull_request"]["types"].remove("unlabeled")

    def missing_http_job(o, a):
        a["ci-server.yml"]["jobs"].pop("http-image-acceptance")

    def missing_bootstrap_proof(o, a):
        a["ci-server.yml"]["jobs"]["http-image-acceptance"]["steps"][-1]["run"] = (
            "uv run python dev/accept_production_http.py"
        )

    def missing_enterprise_http_proof(o, a):
        step = a["ci-server.yml"]["jobs"]["http-image-acceptance"]["steps"][-1]
        step["run"] = step["run"].replace("uv run python dev/accept_enterprise_http.py", "")

    def missing_ee_ruff(o, a):
        for step in a["ci-server.yml"]["jobs"]["server-static-and-unit"]["steps"]:
            if "ruff check --config ../../ee/ruff.toml ../../ee" in str(step.get("run", "")):
                step["run"] = step["run"].replace(
                    "uv run ruff check --config ../../ee/ruff.toml ../../ee", "echo skipped"
                )

    def missing_ee_mypy(o, a):
        for step in a["ci-server.yml"]["jobs"]["server-static-and-unit"]["steps"]:
            if "uv run mypy ../../ee" in str(step.get("run", "")):
                step["run"] = step["run"].replace("uv run mypy ../../ee", "echo skipped")

    def missing_ee_pytest(o, a):
        for step in a["ci-server.yml"]["jobs"]["server-static-and-unit"]["steps"]:
            if "../../ee/pytest.ini" in str(step.get("run", "")):
                step["run"] = "echo skipped"

    def injected_static_gate(o, a):
        for step in a["ci-server.yml"]["jobs"]["server-static-and-unit"]["steps"]:
            if "ruff check --config ../../ee" in str(step.get("run", "")):
                step["run"] = "set +e\n" + step["run"]

    def masked_ee_pytest(o, a):
        for step in a["ci-server.yml"]["jobs"]["server-static-and-unit"]["steps"]:
            if "../../ee/pytest.ini" in str(step.get("run", "")):
                step["run"] = step["run"].rstrip() + "\ntrue\n"

    def missing_server_shards(o, a):
        a["ci-server.yml"]["jobs"].pop("server-unit-shards")

    def soft_server_shards(o, a):
        a["ci-server.yml"]["jobs"]["server-unit-shards"]["continue-on-error"] = True

    def skipped_server_shards(o, a):
        a["ci-server.yml"]["jobs"]["server-unit-shards"]["if"] = "false"

    def incomplete_server_shard_matrix(o, a):
        a["ci-server.yml"]["jobs"]["server-unit-shards"]["strategy"]["matrix"]["shard"] = [0, 1, 2]

    def excluded_server_shard_matrix(o, a):
        a["ci-server.yml"]["jobs"]["server-unit-shards"]["strategy"]["matrix"]["exclude"] = [
            {"shard": 2}
        ]

    def drifted_server_shard_total(o, a):
        step = a["ci-server.yml"]["jobs"]["server-unit-shards"]["steps"][-1]
        step["run"] = step["run"].replace("--total 4", "--total 8")

    def pinned_single_server_shard(o, a):
        step = a["ci-server.yml"]["jobs"]["server-unit-shards"]["steps"][-1]
        step["run"] = step["run"].replace('"${{ matrix.shard }}"', "0")

    def masked_server_shard_pytest(o, a):
        step = a["ci-server.yml"]["jobs"]["server-unit-shards"]["steps"][-1]
        step["run"] = step["run"].rstrip() + " || true\n"

    def injected_shard_prefix(o, a):
        step = a["ci-server.yml"]["jobs"]["server-unit-shards"]["steps"][-1]
        step["run"] = "set +e\n" + step["run"]

    def missing_plan_license_gate(o, a):
        for step in o["jobs"]["plan"]["steps"]:
            if "scripts/ci/check-licenses.py" in str(step.get("run", "")):
                step["run"] = "echo skipped"

    def missing_cargo_advisory_gate(o, a):
        for step in a["ci-rust-desktop.yml"]["jobs"]["rust-and-desktop"]["steps"]:
            if "scripts/ci/check-cargo-advisories.py" in str(step.get("run", "")):
                step["run"] = step["run"].replace(
                    "python3 scripts/ci/check-cargo-advisories.py", "echo skipped"
                )

    def injected_cargo_advisory_line(o, a):
        for step in a["ci-rust-desktop.yml"]["jobs"]["rust-and-desktop"]["steps"]:
            if "scripts/ci/check-cargo-advisories.py" in str(step.get("run", "")):
                step["run"] = "set +e\n" + step["run"]

    def soft_cargo_advisory_job(o, a):
        a["ci-rust-desktop.yml"]["jobs"]["rust-and-desktop"]["continue-on-error"] = True

    def skipped_cargo_advisory_job(o, a):
        a["ci-rust-desktop.yml"]["jobs"]["rust-and-desktop"]["if"] = "false"

    def needs_server_static(o, a):
        a["ci-server.yml"]["jobs"]["server-static-and-unit"]["needs"] = ["missing-gate"]

    def needs_server_shards(o, a):
        a["ci-server.yml"]["jobs"]["server-unit-shards"]["needs"] = ["missing-gate"]

    def needs_rust_desktop(o, a):
        a["ci-rust-desktop.yml"]["jobs"]["rust-and-desktop"]["needs"] = ["missing-gate"]

    def soft_http_failure(o, a):
        a["ci-server.yml"]["jobs"]["http-image-acceptance"]["continue-on-error"] = True

    def skipped_http_job(o, a):
        a["ci-server.yml"]["jobs"]["http-image-acceptance"]["if"] = "false"

    def missing_coldstart(o, a):
        a["ci-server.yml"]["jobs"].pop("community-coldstart")

    def soft_coldstart(o, a):
        a["ci-server.yml"]["jobs"]["community-coldstart"]["continue-on-error"] = True

    def skipped_coldstart(o, a):
        a["ci-server.yml"]["jobs"]["community-coldstart"]["if"] = "false"

    def missing_exchange_live(o, a):
        a["ci-server.yml"]["jobs"].pop("exchange-live")

    def soft_exchange_live(o, a):
        a["ci-server.yml"]["jobs"]["exchange-live"]["continue-on-error"] = True

    def skipped_exchange_live(o, a):
        a["ci-server.yml"]["jobs"]["exchange-live"]["if"] = "false"

    def masked_exchange_live(o, a):
        a["ci-server.yml"]["jobs"]["exchange-live"]["steps"][-1]["run"] += " || true"

    def needs_exchange_live(o, a):
        a["ci-server.yml"]["jobs"]["exchange-live"]["needs"] = "server-static-and-unit"

    def wrong_workdir_exchange_live(o, a):
        a["ci-server.yml"]["jobs"]["exchange-live"]["steps"][-1]["working-directory"] = "."

    def skipped_step_exchange_live(o, a):
        a["ci-server.yml"]["jobs"]["exchange-live"]["steps"][-1]["if"] = "false"

    def soft_step_exchange_live(o, a):
        a["ci-server.yml"]["jobs"]["exchange-live"]["steps"][-1]["continue-on-error"] = True

    def masked_coldstart(o, a):
        a["ci-server.yml"]["jobs"]["community-coldstart"]["steps"][-1]["run"] += " || true"

    def missing_community_suite(o, a):
        for step in a["ci-server.yml"]["jobs"]["community-coldstart"]["steps"]:
            if "test_federation_modes.py" in str(step.get("run", "")):
                step["run"] = "echo omitted"

    def native_proof_step(o):
        return next(
            step
            for step in o["jobs"]["plan"]["steps"]
            if "check-native-packaging.selftest.py" in str(step.get("run", ""))
        )

    def missing_native_proof(o, a):
        step = native_proof_step(o)
        step["run"] = step["run"].replace(
            "python3 scripts/ci/check-native-packaging.selftest.py", "echo omitted"
        )

    def masked_native_proof(o, a):
        step = native_proof_step(o)
        step["run"] = step["run"].replace(
            "python3 scripts/ci/check-native-packaging.selftest.py",
            "python3 scripts/ci/check-native-packaging.selftest.py || true",
        )

    def skipped_native_proof(o, a):
        native_proof_step(o)["if"] = "false"

    def syntax_only_coldstart(o, a):
        for step in a["ci-server.yml"]["jobs"]["community-coldstart"]["steps"]:
            if "run" in step:
                step["shell"] = "bash -n {0}"

    def syntax_only_job_defaults(o, a):
        a["ci-server.yml"]["jobs"]["community-coldstart"]["defaults"] = {
            "run": {"shell": "bash -n {0}"}
        }

    def missing_web_e2e(o, a):
        a["ci-web.yml"]["jobs"].pop("web-e2e")

    def incomplete_web_e2e_shards(o, a):
        a["ci-web.yml"]["jobs"]["web-e2e"]["strategy"]["matrix"]["shard"] = [1, 2]

    def masked_web_e2e(o, a):
        step = a["ci-web.yml"]["jobs"]["web-e2e"]["steps"][-1]
        step["run"] = step["run"].replace("--shard=${{ matrix.shard }}/3", "--shard=1/3")

    def missing_web_layout(o, a):
        a["ci-web.yml"]["jobs"].pop("web-layout")

    def serialized_web_layout(o, a):
        a["ci-web.yml"]["jobs"]["web-layout"]["needs"] = "web-e2e"

    def dropped_android_token_check(o, a):
        steps = a["ci-android.yml"]["jobs"]["android-checks"]["steps"]
        a["ci-android.yml"]["jobs"]["android-checks"]["steps"] = [
            s for s in steps if "check-native-tokens.py" not in str(s.get("run", ""))
        ]

    def dropped_ios_token_check(o, a):
        steps = a["ci-ios.yml"]["jobs"]["ios-checks"]["steps"]
        a["ci-ios.yml"]["jobs"]["ios-checks"]["steps"] = [
            s for s in steps if "check-native-tokens.py" not in str(s.get("run", ""))
        ]

    def syntax_only_workflow_defaults(o, a):
        a["ci-server.yml"]["defaults"] = {"run": {"shell": "bash -n {0}"}}

    cases = [
        (
            syntax_only_coldstart,
            "Community cold-start acceptance requires both unmasked controller proofs",
        ),
        (
            syntax_only_job_defaults,
            "Community cold-start acceptance requires both unmasked controller proofs",
        ),
        (
            syntax_only_workflow_defaults,
            "Community cold-start acceptance requires both unmasked controller proofs",
        ),
        (
            missing_community_suite,
            "Community regression discovery requires unmasked suite test_federation_modes.py",
        ),
        (crosswired_output, "plan output `web` must be exactly"),
        (wrong_output_step, "plan output `web` must be exactly"),
        (swapped_workflows, "job `web` must call exactly ./.github/workflows/ci-web.yml"),
        (wrong_selector, "job `web` must use its `web` plan selector"),
        (missing_wasm, "ci-ok jobs and needs must include plan and every expected selected job"),
        (missing_native_bridge, "ci-ok jobs and needs must include plan and every expected selected job"),
        (crosswired_native_bridge, "job `native-crypto-bridge` must use its `rust` plan selector"),
        (wrong_native_workflow, "job `native-crypto-bridge` must call exactly ./.github/workflows/ci-native-crypto-bridge.yml"),
        (permissive_judge, "ci-ok judge accepted invalid evidence"),
        (missing_coldstart, "Community cold-start acceptance job is missing"),
        (soft_coldstart, "Community cold-start acceptance must be mandatory"),
        (skipped_coldstart, "Community cold-start acceptance must be mandatory"),
        (
            masked_coldstart,
            "Community cold-start acceptance requires both unmasked controller proofs",
        ),
        (missing_native_proof, "native packaging and workflow refusal proofs must be mandatory"),
        (masked_native_proof, "native packaging and workflow refusal proofs must be mandatory"),
        (skipped_native_proof, "native packaging and workflow refusal proofs must be mandatory"),
        (missing_http_job, "server HTTP image acceptance job is missing"),
        (
            missing_bootstrap_proof,
            "server HTTP image acceptance must run all three unmasked proofs",
        ),
        (
            missing_enterprise_http_proof,
            "server HTTP image acceptance must run all three unmasked proofs",
        ),
        (missing_ee_ruff, "server-static-and-unit must run unmasked ruff check across ee/"),
        (missing_ee_mypy, "server-static-and-unit must run unmasked mypy across ee/"),
        (missing_ee_pytest, "server-static-and-unit must run unmasked pytest across ee/"),
        (
            injected_static_gate,
            "server-static-and-unit must run exact unmasked static and policy gates",
        ),
        (masked_ee_pytest, "server-static-and-unit must run unmasked pytest across ee/"),
        (missing_server_shards, "server-unit-shards job is missing"),
        (soft_server_shards, "server-unit-shards must be mandatory"),
        (skipped_server_shards, "server-unit-shards must be mandatory"),
        (
            incomplete_server_shard_matrix,
            "server-unit-shards must run fail-fast: false across exact matrix shards [0, 1, 2, 3] without include/exclude",
        ),
        (
            excluded_server_shard_matrix,
            "server-unit-shards must run fail-fast: false across exact matrix shards [0, 1, 2, 3] without include/exclude",
        ),
        (
            drifted_server_shard_total,
            "server-unit-shards must run unmasked shard selftest, exact 4-shard mapfile selection, and pytest",
        ),
        (
            pinned_single_server_shard,
            "server-unit-shards must run unmasked shard selftest, exact 4-shard mapfile selection, and pytest",
        ),
        (
            masked_server_shard_pytest,
            "server-unit-shards must run unmasked shard selftest, exact 4-shard mapfile selection, and pytest",
        ),
        (
            injected_shard_prefix,
            "server-unit-shards must run unmasked shard selftest, exact 4-shard mapfile selection, and pytest",
        ),
        (
            missing_plan_license_gate,
            "external npm dependency licence gate must be mandatory in plan",
        ),
        (
            missing_cargo_advisory_gate,
            "rust-and-desktop must run unmasked Cargo.lock advisory gate and selftest",
        ),
        (
            injected_cargo_advisory_line,
            "rust-and-desktop must run unmasked Cargo.lock advisory gate and selftest",
        ),
        (soft_cargo_advisory_job, "rust-and-desktop must be mandatory"),
        (skipped_cargo_advisory_job, "rust-and-desktop must be mandatory"),
        (needs_server_static, "server-static-and-unit must have no prerequisites"),
        (needs_server_shards, "server-unit-shards must have no prerequisites"),
        (needs_rust_desktop, "rust-and-desktop must have no prerequisites"),
        (soft_http_failure, "server HTTP image acceptance must be mandatory"),
        (skipped_http_job, "server HTTP image acceptance must be mandatory"),
        (missing_exchange_live, "Matrix Session Exchange live proofs job is missing"),
        (soft_exchange_live, "Matrix Session Exchange live proofs job must be mandatory"),
        (skipped_exchange_live, "Matrix Session Exchange live proofs job must be mandatory"),
        (
            masked_exchange_live,
            "Matrix Session Exchange live proofs job must run the unmasked live harness",
        ),
        (
            needs_exchange_live,
            "Matrix Session Exchange live proofs job must have no prerequisites",
        ),
        (
            wrong_workdir_exchange_live,
            "Matrix Session Exchange live proofs job must run the unmasked live harness",
        ),
        (
            skipped_step_exchange_live,
            "Matrix Session Exchange live proofs job must run the unmasked live harness",
        ),
        (
            soft_step_exchange_live,
            "Matrix Session Exchange live proofs job must run the unmasked live harness",
        ),
        (drop_need, "job `web` is not in `ci-ok` needs"),
        (drop_always, "must run `if: always()`"),
        (add_job, "job `extra` is not in `ci-ok` needs"),
        (area_push, "ci-web.yml must trigger only on workflow_call"),
        (uncalled, "ci-ios.yml is a CI area that ci.yml never calls"),
        (missing_web_e2e, "web-e2e job is missing"),
        (incomplete_web_e2e_shards, "web-e2e must run fail-fast: false across exact matrix shards [1, 2, 3] without include/exclude"),
        (masked_web_e2e, "web-e2e must run unmasked 3-shard Playwright suite with fresh shard-report verification"),
        (missing_web_layout, "web-layout job is missing"),
        (serialized_web_layout, "web-layout must depend directly on web to stay parallel with web-e2e"),
        (dropped_android_token_check, "ci-android.yml job `android-checks` must run unmasked check-native-tokens.py"),
        (dropped_ios_token_check, "ci-ios.yml job `ios-checks` must run unmasked check-native-tokens.py"),
        (missing_target, "calls ./.github/workflows/ci-webz.yml, which does not exist"),
        (ungated, "job `server` is not gated by the plan"),
        (lax_judge, "ci-ok must execute its Python results judge directly"),
        (plan_output, "plan outputs"),
        (no_sync, "must run on every push to a pull request"),
        (no_label, "must rerun label-sensitive gates on labeled"),
        (no_unlabel, "must rerun label-sensitive gates on unlabeled"),
    ]
    failed = []
    for mutate, expected in cases:
        orch, areas = copy.deepcopy(base_orch), copy.deepcopy(base_areas)
        mutate(orch, areas)
        problems = check(orch, areas, root)
        if not any(expected in p for p in problems):
            failed.append(f"{mutate.__name__}: expected {expected!r}, got {problems}")
    # Discover a future suite from an independent on-disk tree: a fixed filename list
    # would accept this missing proof, and --root must control discovery as well as YAML.
    with tempfile.TemporaryDirectory() as folder:
        fixture_root = Path(folder)
        community = fixture_root / "deploy/community"
        community.mkdir(parents=True)
        for path in (root / "deploy/community").glob("test_*.py"):
            (community / path.name).touch()
        if check(base_orch, base_areas, fixture_root):
            failed.append("Community fixture baseline must pass")
        future = community / "test_future_regression.py"
        future.touch()
        expected = f"Community regression discovery requires unmasked suite {future.name}"
        if expected not in check(base_orch, base_areas, fixture_root):
            failed.append("new on-disk Community suite escaped discovery")
        areas = copy.deepcopy(base_areas)
        proof = {
            "run": "uv run --no-project --python 3.12 python -m unittest discover"
            f" -s deploy/community -p {future.name}",
        }
        proof_steps = areas["ci-server.yml"]["jobs"]["community-coldstart"]["steps"]
        proof_steps.append(proof)
        if check(base_orch, areas, fixture_root):
            failed.append("new Community suite with its proof must pass")
        for key, value in (
            ("if", "true"),
            ("continue-on-error", True),
            ("working-directory", "apps/server"),
            ("shell", "bash -n {0}"),
            ("shell", "true"),
            ("shell", ":"),
        ):
            proof[key] = value
            if expected not in check(base_orch, areas, fixture_root):
                failed.append(f"new Community suite with {key} escaped refusal")
            del proof[key]
    proof_steps = (
        (ORCHESTRATOR, "plan", "check-native-packaging.selftest.py"),
        (ORCHESTRATOR, "plan", "scripts/ci/check-licenses.py"),
        ("ci-server.yml", "http-image-acceptance", "accept_bootstrap_http.py"),
        ("ci-server.yml", "server-static-and-unit", "ruff check --config ../../ee"),
        ("ci-server.yml", "server-static-and-unit", "uv run mypy ../../ee"),
        ("ci-server.yml", "server-static-and-unit", "../../ee/pytest.ini"),
        ("ci-server.yml", "server-unit-shards", "select_pytest_shard.py"),
        ("ci-rust-desktop.yml", "rust-and-desktop", "check-cargo-advisories.py"),
        ("ci-server.yml", "community-coldstart", "accept_coldstart.py"),
        ("ci-server.yml", "exchange-live", "dev.exchange_live.run"),
        ("ci-web.yml", "web-e2e", "check-web-e2e-shard-report.py"),
        ("ci-web.yml", "web-layout", "npm run test:layout"),
        ("ci-ios.yml", "ios-checks", "check-native-tokens.py"),
        ("ci-android.yml", "android-checks", "check-native-tokens.py"),
    )
    shell_mutations = 0
    for filename, job_name, marker in proof_steps:
        for scope in ("step", "job", "workflow"):
            for field, value in (
                ("shell", "bash -n {0}"),
                ("shell", "true {0}"),
                ("BASH_ENV", "startup.sh"),
                ("ENV", ""),
                ("SHELLOPTS", "noexec"),
                ("BASHOPTS", "extdebug"),
            ):
                orch, areas = copy.deepcopy(base_orch), copy.deepcopy(base_areas)
                workflow = orch if filename == ORCHESTRATOR else areas[filename]
                job = workflow["jobs"][job_name]
                step = next(step for step in job["steps"] if marker in step.get("run", ""))
                target = {"workflow": workflow, "job": job, "step": step}[scope]
                if field == "shell":
                    if scope != "step":
                        target = target.setdefault("defaults", {}).setdefault("run", {})
                    target[field] = value
                else:
                    target.setdefault("env", {})[field] = value
                if not check(orch, areas, root):
                    failed.append(f"{filename} {job_name} accepted {scope} {field}={value!r}")
                shell_mutations += 1
    for filename in (ORCHESTRATOR, *base_areas):
        for scope in ("job", "workflow"):
            orch, areas = copy.deepcopy(base_orch), copy.deepcopy(base_areas)
            workflow = orch if filename == ORCHESTRATOR else areas[filename]
            job = next(job for job in workflow["jobs"].values() if "steps" in job)
            target = job if scope == "job" else workflow
            target["defaults"] = {"run": {"shell": "true {0}"}}
            for step in job["steps"]:
                if "run" in step:
                    step["shell"] = "bash"
            if not check(orch, areas, root):
                failed.append(f"{filename} accepted unsafe {scope} shell defaults")
            target["defaults"]["run"]["shell"] = "bash"
            if check(orch, areas, root):
                failed.append(f"{filename} refused explicit bash at {scope}")
            shell_mutations += 1
    if failed:
        sys.exit("check-ci-aggregate selftest FAILED:\n  " + "\n  ".join(failed))
    print(
        f"OK: check-ci-aggregate refused {len(cases)} wiring mutations, {shell_mutations} shell/environment mutations and dynamic Community discovery mutations"
    )


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--root", type=Path, default=ROOT)
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args()
    if args.selftest:
        selftest(args.root)
        return
    problems = check(*load(args.root), root=args.root)
    if problems:
        sys.exit("check-ci-aggregate:\n  " + "\n  ".join(problems))
    print("OK: every CI job is aggregated by ci-ok, and every area runs only through ci.yml")


if __name__ == "__main__":
    main()
