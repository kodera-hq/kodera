"""The Matrix session exchange's contract file, as SRV-ADR-0027 states it (IC-3, the file half).

Reads `contracts/matrix-session.openapi.yaml`, its canonical copy under `packages/api-contract/`,
the ADR's fragment and `docs/api/CONVENTIONS.md` §14. The route itself is not built here: a
contract test that posts to the advertised URL belongs to the integration slice (I2).

- the servers and the paths are the ADR's: the client-API origin and the two full paths;
- the `200` that carries the session requires `Cache-Control: no-store`;
- every `409`, `429` and `503` carries a required `Retry-After`, an integer of at least 1, and a
  mutated copy that loses it is refused by name;
- `account-not-ready`'s `Retry-After` is 30 while the account is not ready, and the ADR's
  formula within the sign-out margin, in the contract, the ADR's fragment and §14 alike;
- the problem registry is the §6 types the exchange shares plus exactly the four of its own,
  and §14's exchange table lists exactly those four, none of them in Core's `ProblemType`;
- each answer's annotated `type` is answered at its own registered status, on its own operation,
  and the annotations are the fragment's;
- the canonical copy and the server copy are byte-identical, and the parity script says so,
  refuses one changed byte in either, and passes its own self-test.
"""

import copy
import json
import re
import shutil
import subprocess
from pathlib import Path

import pytest
import yaml

ROOT = Path(__file__).resolve().parents[1]
REPO = ROOT.parents[1]
CONTRACT = ROOT / "contracts" / "matrix-session.openapi.yaml"
CANONICAL = REPO / "packages" / "api-contract" / "matrix-session.openapi.yaml"
CORE = ROOT / "contracts" / "core-api.openapi.yaml"
ADR = ROOT / "docs" / "adr" / "0027-matrix-session-exchange-for-native-clients.md"
CONVENTIONS = ROOT / "docs" / "api" / "CONVENTIONS.md"
PARITY = ROOT / "contracts" / "check-contract-parity.sh"
PARITY_SELFTEST = ROOT / "contracts" / "check-contract-parity.selftest.sh"
PACKAGE = REPO / "packages" / "api-contract" / "package.json"

PROBLEMS = "https://kodera.io/problems/"
EXCHANGE = "/_kodera/matrix/session"
SIGN_OUT = "/_kodera/matrix/session/sign-out"
RETRYABLE = ("409", "429", "503")
RETRYABLE_ANSWERS = [
    f"{EXCHANGE} post 409",
    f"{EXCHANGE} post 429",
    f"{EXCHANGE} post 503",
    f"{SIGN_OUT} post 429",
    f"{SIGN_OUT} post 503",
]
SHARED_WITH_CORE = {
    "malformed-request",
    "unauthenticated",
    "payload-too-large",
    "unsupported-media-type",
    "rate-limited",
}
OWN = {
    "account-not-ready": 409,
    "access-ended": 403,
    "exchange-unavailable": 503,
    "header-too-large": 431,
}
REGISTERED = {
    "malformed-request": 400,
    "unauthenticated": 401,
    "payload-too-large": 413,
    "unsupported-media-type": 415,
    "rate-limited": 429,
    **OWN,
}
# The `type` each answer is annotated with, per operation. Every type the exchange can return
# is answered by the exchange; the sign-out annotates the two of its own it can return.
ANNOTATED = {
    EXCHANGE: {str(status): name for name, status in REGISTERED.items()},
    SIGN_OUT: {"431": "header-too-large", "503": "exchange-unavailable"},
}
# SRV-ADR-0027, "What the service does, in order": the signed-out Retry-After, and the inclusive
# cutoff of the margin it applies to (the agent's `admit`).
SIGN_OUT_FORMULA = "max(1, watermark + 31 - min(now, iat))"
SIGN_OUT_CUTOFF = "iat is at most this device's sign-out watermark"
SECTION = "### Matrix session exchange problem types"
ANSWER = re.compile(r"^        '(\d{3})': \{.*\}(?: +# ([a-z-]+)\b.*)?$")
PATH_KEY = re.compile(r"^  (/\S+):$")
ROW = re.compile(r"^\| `([a-z-]+)` \| (\d{3}) \|")


def load(path):
    return yaml.safe_load(path.read_text(encoding="utf-8"))


def adr_fragment_text():
    text = ADR.read_text(encoding="utf-8")
    start = text.index("```yaml\nopenapi: 3.1.0\n") + len("```yaml\n")
    return text[start : text.index("\n```\n", start)]


def adr_fragment():
    return yaml.safe_load(adr_fragment_text())


def plain(text):
    """Text with the ADR's minus sign as ASCII and every run of whitespace as one space."""
    return " ".join(text.replace("\u2212", "-").split())


def annotations(text):
    """`{path: {status: type}}` from the `# <type>` comment on each one-line answer of a path.

    The answers share the `Problem` and `Retryable` responses, so the comment is where the file
    says which `type` an operation returns at which status; YAML drops it on load.
    """
    found, path = {}, None
    for line in text.splitlines():
        if key := PATH_KEY.match(line):
            path = key.group(1)
            found[path] = {}
        elif line and not line.startswith("  "):
            path = None
        elif path and (answer := ANSWER.match(line)) and answer.group(2):
            found[path][answer.group(1)] = answer.group(2)
    return found


def misregistered(found):
    """Each `<path> <status> <type>` annotated where §14 or §6 does not register that type."""
    return [
        f"{path} {status} {name}"
        for path, answers in found.items()
        for status, name in answers.items()
        if str(REGISTERED.get(name)) != status
    ]


def resolve(document, node):
    while isinstance(node, dict) and "$ref" in node:
        pointer = node["$ref"]
        assert pointer.startswith("#/"), pointer
        node = document
        for part in pointer[2:].split("/"):
            node = node[part]
    return node


def retryable_without_retry_after(document):
    """Each `<path> <method> <status>` whose answer lacks a required integer Retry-After >= 1."""
    missing = []
    for path, item in document["paths"].items():
        for method, operation in item.items():
            for status, answer in operation["responses"].items():
                if status not in RETRYABLE:
                    continue
                headers = resolve(document, answer).get("headers", {})
                header = resolve(document, headers.get("Retry-After"))
                schema = resolve(document, (header or {}).get("schema"))
                if not (
                    isinstance(header, dict)
                    and header.get("required") is True
                    and schema == {"type": "integer", "minimum": 1}
                ):
                    missing.append(f"{path} {method} {status}")
    return missing


def exchange_rows():
    """The `type` suffixes and statuses of §14's session exchange table."""
    text = CONVENTIONS.read_text(encoding="utf-8")
    assert text.count(SECTION) == 1, "the exchange's registry section is missing or repeated"
    start = text.index(SECTION)
    section = text[start : text.index("\n## ", start)]
    rows = [m for line in section.splitlines() if (m := ROW.match(line))]
    names = [m.group(1) for m in rows]
    assert len(names) == len(set(names)), f"a type is listed twice: {names}"
    return {m.group(1): int(m.group(2)) for m in rows}


def run_parity(root=None):
    bash = shutil.which("bash")
    assert bash, "bash is needed to run the parity script"
    arguments = [bash, str(PARITY)] + ([str(root)] if root else [])
    return subprocess.run(  # noqa: S603 - the repository's own script, fixed arguments
        arguments, capture_output=True, text=True, timeout=60, check=False
    )


def test_the_servers_are_the_adrs_client_api_origin():
    contract, fragment = load(CONTRACT), adr_fragment()
    assert contract["servers"] == fragment["servers"]
    (server,) = contract["servers"]
    assert server["url"] == "https://{client_api_host}"
    assert set(server["variables"]) == {"client_api_host"}


def test_the_paths_are_the_adrs_full_paths_and_operations():
    contract, fragment = load(CONTRACT), adr_fragment()
    assert set(contract["paths"]) == {EXCHANGE, SIGN_OUT} == set(fragment["paths"])
    for path, item in contract["paths"].items():
        assert set(item) == {"post"} == set(fragment["paths"][path]), path
        mine, adr = item["post"], fragment["paths"][path]["post"]
        assert {k: v for k, v in mine.items() if k != "summary"} == adr, path
    assert contract["paths"][EXCHANGE]["post"]["operationId"] == "exchangeMatrixSession"
    assert contract["paths"][SIGN_OUT]["post"]["operationId"] == "signOutMatrixDevices"


def test_the_components_are_the_adrs():
    contract, fragment = load(CONTRACT), adr_fragment()
    assert contract["components"] == fragment["components"]
    assert contract["openapi"] == fragment["openapi"] == "3.1.0"
    assert contract["info"]["version"] == fragment["info"]["version"] == "1.0.0"


def test_the_session_answer_requires_cache_control_no_store():
    for document in (load(CONTRACT), adr_fragment()):
        ok = document["paths"][EXCHANGE]["post"]["responses"]["200"]
        assert ok["headers"]["Cache-Control"] == {"required": True, "schema": {"const": "no-store"}}


def test_account_not_ready_states_both_retry_after_cases():
    adr = plain(ADR.read_text(encoding="utf-8"))
    assert f"`Retry-After` is `{SIGN_OUT_FORMULA}` seconds" in adr
    assert (
        "Refuses when `iat` is not later than the sign-out watermark of `device_id` plus 30 s"
        in adr
    )
    for source in (CONTRACT.read_text(encoding="utf-8"), adr_fragment_text()):
        document = yaml.safe_load(source)
        retryable = plain(document["components"]["responses"]["Retryable"]["description"])
        assert "30 while the member's account is not ready" in retryable
        assert f"{SIGN_OUT_CUTOFF} (the time of its last sign-out) + 30 s" in retryable
        assert SIGN_OUT_FORMULA in retryable
        (note,) = [line for line in source.splitlines() if line.startswith("        '409':")]
        assert "Retry-After 30 while the account is not ready" in note
        assert f"{SIGN_OUT_CUTOFF} + 30 s), {SIGN_OUT_FORMULA}" in plain(note)
        for narrower in ("predates", "issued before"):
            assert narrower not in retryable and narrower not in note
    (row,) = [
        line
        for line in CONVENTIONS.read_text(encoding="utf-8").splitlines()
        if line.startswith("| `account-not-ready` |")
    ]
    assert "its `iat` is at most this device's sign-out watermark" in row
    assert "30 while the account is not ready" in row
    assert f"`{SIGN_OUT_FORMULA}`" in row
    assert "issued before" not in row


def test_every_retryable_answer_carries_a_required_retry_after():
    contract = load(CONTRACT)
    answered = [
        f"{path} post {status}"
        for path, item in contract["paths"].items()
        for status in item["post"]["responses"]
        if status in RETRYABLE
    ]
    assert answered == RETRYABLE_ANSWERS
    assert retryable_without_retry_after(contract) == []


@pytest.mark.parametrize(
    ("mutation", "expected"),
    [
        ("drop-header", RETRYABLE_ANSWERS),
        ("optional", RETRYABLE_ANSWERS),
        ("exchange-409-as-problem", [f"{EXCHANGE} post 409"]),
        ("sign-out-503-as-problem", [f"{SIGN_OUT} post 503"]),
        ("sign-out-429-inline", [f"{SIGN_OUT} post 429"]),
    ],
)
def test_a_retryable_answer_without_retry_after_is_named(mutation, expected):
    contract = copy.deepcopy(load(CONTRACT))
    retryable = contract["components"]["responses"]["Retryable"]
    problem = {"$ref": "#/components/responses/Problem"}
    if mutation == "drop-header":
        del retryable["headers"]["Retry-After"]
    elif mutation == "optional":
        retryable["headers"]["Retry-After"]["required"] = False
    elif mutation == "exchange-409-as-problem":
        contract["paths"][EXCHANGE]["post"]["responses"]["409"] = problem
    elif mutation == "sign-out-503-as-problem":
        contract["paths"][SIGN_OUT]["post"]["responses"]["503"] = problem
    else:
        contract["paths"][SIGN_OUT]["post"]["responses"]["429"] = {"description": "Retry later."}
    assert retryable_without_retry_after(contract) == expected


def test_the_problem_registry_is_the_shared_types_and_the_four_own():
    enum = load(CONTRACT)["components"]["schemas"]["Problem"]["properties"]["type"]["enum"]
    assert all(member.startswith(PROBLEMS) for member in enum)
    suffixes = [member.removeprefix(PROBLEMS) for member in enum]
    assert len(suffixes) == len(set(suffixes))
    assert set(suffixes) == SHARED_WITH_CORE | set(OWN)


def test_conventions_lists_exactly_the_four_own_types_outside_cores_registry():
    rows = exchange_rows()
    assert rows == OWN
    core = {
        member.removeprefix(PROBLEMS)
        for member in load(CORE)["components"]["schemas"]["ProblemType"]["enum"]
    }
    assert set(OWN).isdisjoint(core), "an exchange type entered Core's registry (§6)"
    assert core >= SHARED_WITH_CORE, "a type the exchange shares with §6 left Core's registry"


def test_each_type_answers_at_its_registered_status_on_its_operation():
    contract_text = CONTRACT.read_text(encoding="utf-8")
    found = annotations(contract_text)
    assert found == ANNOTATED
    assert misregistered(found) == []
    assert annotations(adr_fragment_text()) == found
    contract = yaml.safe_load(contract_text)
    for path, answers in found.items():
        assert set(answers) <= set(contract["paths"][path]["post"]["responses"]), path


@pytest.mark.parametrize(
    ("first", "second", "expected"),
    [
        (
            "account-not-ready",
            "access-ended",
            [f"{EXCHANGE} 403 account-not-ready", f"{EXCHANGE} 409 access-ended"],
        ),
        (
            "exchange-unavailable",
            "header-too-large",
            [
                f"{EXCHANGE} 431 exchange-unavailable",
                f"{EXCHANGE} 503 header-too-large",
                f"{SIGN_OUT} 431 exchange-unavailable",
                f"{SIGN_OUT} 503 header-too-large",
            ],
        ),
    ],
)
def test_two_swapped_annotations_are_named(first, second, expected):
    text = CONTRACT.read_text(encoding="utf-8")
    swapped = re.sub(
        rf"# ({first}|{second})\b",
        lambda m: f"# {second if m.group(1) == first else first}",
        text,
    )
    assert swapped != text
    assert sorted(misregistered(annotations(swapped))) == expected


def test_the_package_publishes_the_contract():
    manifest = json.loads(PACKAGE.read_text(encoding="utf-8"))
    assert "matrix-session.openapi.yaml" in manifest["files"]
    assert manifest["exports"]["./matrix-session.openapi.yaml"] == "./matrix-session.openapi.yaml"


def test_the_server_copy_is_the_canonical_bytes_and_the_parity_script_agrees():
    assert CONTRACT.read_bytes() == CANONICAL.read_bytes()
    assert not (REPO / "apps" / "web" / "contracts" / "matrix-session.openapi.yaml").exists()
    result = run_parity()
    assert result.returncode == 0, result.stderr
    assert "contract parity passed: 5 copies" in result.stdout


def test_the_parity_self_test_passes():
    bash = shutil.which("bash")
    assert bash, "bash is needed to run the parity self-test"
    result = subprocess.run(  # noqa: S603 - the repository's own script, no arguments
        [bash, str(PARITY_SELFTEST)], capture_output=True, text=True, timeout=120, check=False
    )
    assert result.returncode == 0, result.stdout + result.stderr
    assert "contract parity self-test passed:" in result.stdout


@pytest.mark.parametrize("side", ["packages/api-contract", "apps/server/contracts"])
def test_one_changed_byte_in_either_copy_fails_the_parity_script(tmp_path, side):
    everywhere = ("packages/api-contract", "apps/server/contracts", "apps/web/contracts")
    for name, directories in (
        ("core-api.openapi.yaml", everywhere),
        ("agent-api.openapi.yaml", everywhere),
        ("matrix-session.openapi.yaml", everywhere[:2]),
    ):
        for directory in directories:
            (tmp_path / directory).mkdir(parents=True, exist_ok=True)
            shutil.copyfile(REPO / directory / name, tmp_path / directory / name)
    assert run_parity(tmp_path).returncode == 0
    target = tmp_path / side / "matrix-session.openapi.yaml"
    data = bytearray(target.read_bytes())
    data[data.index(b"Retry-After: {required: true")] ^= 0x20
    target.write_bytes(bytes(data))
    result = run_parity(tmp_path)
    assert result.returncode == 1
    assert (
        "PARITY: apps/server/contracts/matrix-session.openapi.yaml differs from "
        "packages/api-contract/matrix-session.openapi.yaml"
    ) in result.stderr.splitlines()
