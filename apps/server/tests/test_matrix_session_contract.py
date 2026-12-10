"""The Matrix session exchange's contract file, as SRV-ADR-0027 states it (IC-3, the file half).

Reads `contracts/matrix-session.openapi.yaml`, its canonical copy under `packages/api-contract/`,
the ADR's fragment and `docs/api/CONVENTIONS.md` §14. The route itself is not built here: a
contract test that posts to the advertised URL belongs to the integration slice (I2).

- the servers and the paths are the ADR's: the client-API origin and the two full paths;
- every `409`, `429` and `503` carries a required `Retry-After`, an integer of at least 1, and a
  mutated copy that loses it is refused by name;
- the problem registry is the §6 types the exchange shares plus exactly the four of its own,
  and §14's exchange table lists exactly those four, none of them in Core's `ProblemType`;
- the canonical copy and the server copy are byte-identical, and the parity script says so and
  refuses one changed byte in either.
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
SECTION = "### Matrix session exchange problem types"
ROW = re.compile(r"^\| `([a-z-]+)` \| (\d{3}) \|")


def load(path):
    return yaml.safe_load(path.read_text(encoding="utf-8"))


def adr_fragment():
    text = ADR.read_text(encoding="utf-8")
    start = text.index("```yaml\nopenapi: 3.1.0\n") + len("```yaml\n")
    return yaml.safe_load(text[start : text.index("\n```\n", start)])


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


def test_the_own_types_answer_at_their_registered_status():
    contract = load(CONTRACT)
    statuses = {
        status for item in contract["paths"].values() for status in item["post"]["responses"]
    }
    assert {str(status) for status in OWN.values()} <= statuses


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
