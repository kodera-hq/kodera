"""The Matrix session exchange's contract file, as SRV-ADR-0027 states it (IC-3, the file half).

Reads `contracts/matrix-session.openapi.yaml`, its canonical copy under `packages/api-contract/`,
the ADR's fragment and `docs/api/CONVENTIONS.md` §14. The route itself is not built here: a
contract test that posts to the advertised URL belongs to the integration slice (I2).

- the contract is the ADR's fragment byte for byte, but for the licence, the contract marker and
  the operation summaries the lint needs, and exactly two documented differences that the ADR's
  decision prose requires and its accepted fragment does not state: the session answer's required
  `Cache-Control`, and `account-not-ready`'s `Retry-After` within the sign-out margin;
- the ADR itself is the record as accepted: an Accepted ADR changes only its Status;
- the servers and the paths are the ADR's: the client-API origin and the two full paths;
- the `200` that carries the session requires `Cache-Control: no-store`;
- every `409`, `429` and `503` carries a required `Retry-After`, an integer of at least 1, and a
  mutated copy that loses it is refused by name;
- `account-not-ready`'s `Retry-After` is 30 while the account is not ready, and the ADR's
  formula within the sign-out margin, in the contract and §14 alike;
- the problem registry is the §6 types the exchange shares plus exactly the four of its own,
  and §14's exchange table lists exactly those four, none of them in Core's `ProblemType`;
- each answer's annotated `type` is answered at its own registered status, on its own operation,
  and the annotations are the fragment's;
- the canonical copy and the server copy are byte-identical, and the parity script says so,
  refuses one changed byte in either, and passes its own self-test.
"""

import copy
import hashlib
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
# ADR-0027 as accepted in 20c7d32f (git blob 77615797ae165c612827db56c7d15f10aaaee8f7): the
# SHA-256 of its text with the Status line emptied, since Status is the one thing an Accepted ADR
# may still change (docs/adr/README.md).
ADR_AS_ACCEPTED = "a8a95eb1445f5b122ba32c10c53f06d14aa3ad7036b1542d08f5d3dbcc98bb5f"
# What the contract adds to the ADR's fragment so that it is a published contract like the
# others: the licence and contract marker of every contract, and the operation summaries the
# `recommended` lint requires. Each is an added key; none changes what the fragment states.
PACKAGING = {
    "licence and contract marker": (
        "    no CORS; no redirect is ever followed.\nservers:\n",
        "    no CORS; no redirect is ever followed.\n"
        "  license:\n"
        "    name: Apache-2.0\n"
        "    identifier: Apache-2.0\n"
        "  x-kodera-contract: matrix-session\n"
        "servers:\n",
    ),
    "exchange summary": (
        "      operationId: exchangeMatrixSession\n",
        "      operationId: exchangeMatrixSession\n"
        "      summary: Exchange a realm ID token for a Matrix session\n",
    ),
    "sign-out summary": (
        "      operationId: signOutMatrixDevices\n",
        "      operationId: signOutMatrixDevices\n"
        "      summary: Sign one installation's devices out of this homeserver\n",
    ),
}
# The closed list of the contract's differences from the ADR's accepted fragment: exactly two,
# each required by the ADR's decision prose, which the fragment states more loosely. The ADR is
# not edited after acceptance (docs/adr/README.md), so the contract carries them and the ADR does
# not. A third difference, or the loss of one of these two, fails
# `test_the_contract_is_the_fragment_with_exactly_the_two_documented_differences`.
DOCUMENTED = {
    # (a) ADR-0027, "What the service does, in order", the answer (~:136): "Synapse's answer
    # reduced to the contract's fields, with `Cache-Control: no-store`." Every session answer
    # carries it, so the contract makes the header required; the fragment leaves it optional.
    "cache-control-required": (
        (
            "            Cache-Control: {schema: {const: no-store}}\n",
            "            Cache-Control: {required: true, schema: {const: no-store}}\n",
        ),
    ),
    # (b) ADR-0027, the agent's `admit` (~:95): refused "when `iat` is not later than the sign-out
    # watermark of `device_id` plus 30 s", and the outcome mapping (~:123): for `signed-out`,
    # "`Retry-After` is `max(1, watermark + 31 − min(now, iat))` seconds". The fragment's
    # Retryable description and its 409 note say 30, for a token that "predates" or was "issued
    # before" the sign-out; the contract states the margin's inclusive cutoff and the formula.
    "account-not-ready-sign-out-margin": (
        (
            "        Retry no sooner than Retry-After seconds, with a fresh ID token: 30 for"
            " account-not-ready (the\n"
            "        sign-out margin when the ID token predates this device's sign-out), 15 for"
            " every\n"
            "        exchange-unavailable, and the limit's own wait for rate-limited. The client's"
            " back-off and\n"
            '        fallback are in the record\'s "Availability and fallback".\n',
            "        Retry no sooner than Retry-After seconds, with a fresh ID token."
            " account-not-ready has two\n"
            "        cases: 30 while the member's account is not ready; within the sign-out margin,"
            " when the\n"
            "        refused ID token's iat is at most this device's sign-out watermark (the time of"
            " its last\n"
            "        sign-out) + 30 s, max(1, watermark + 31 - min(now, iat)) on the server's clock,"
            " so that the\n"
            "        next fresh ID token clears the margin. exchange-unavailable: 15 for every"
            " cause.\n"
            "        rate-limited: the limit's own wait. The client's back-off and fallback are in"
            " the record's\n"
            '        "Availability and fallback".\n',
        ),
        (
            "        '409': {$ref: '#/components/responses/Retryable'} # account-not-ready,"
            " Retry-After 30 (an ID token issued before this device's sign-out: the sign-out"
            " margin): one retry, then the interactive fallback where available\n",
            "        '409': {$ref: '#/components/responses/Retryable'} # account-not-ready:"
            " Retry-After 30 while the account is not ready; within the sign-out margin (the ID"
            " token's iat is at most this device's sign-out watermark + 30 s),"
            " max(1, watermark + 31 - min(now, iat)); one retry, then the interactive fallback"
            " where available\n",
        ),
    ),
}
# The same differences, as the parsed documents see them: JSON pointers where the contract's value
# is not the fragment's. The 409 note is a comment, which parsing drops.
EXCHANGE_POINTER = "/paths/~1_kodera~1matrix~1session/post"
DEVIATIONS = [
    "/components/responses/Retryable/description",
    "/info/license",
    "/info/x-kodera-contract",
    f"{EXCHANGE_POINTER}/responses/200/headers/Cache-Control/required",
    f"{EXCHANGE_POINTER}/summary",
    "/paths/~1_kodera~1matrix~1session~1sign-out/post/summary",
]
SECTION = "### Matrix session exchange problem types"
ANSWER = re.compile(r"^        '(\d{3})': \{.*\}(?: +# ([a-z-]+)\b.*)?$")
PATH_KEY = re.compile(r"^  (/\S+):$")
ROW = re.compile(r"^\| `([a-z-]+)` \| (\d{3}) \|")


def load(path):
    return yaml.safe_load(path.read_text(encoding="utf-8"))


def read_raw_utf8(path: Path) -> str:
    return path.read_bytes().decode("utf-8")


def adr_fragment_text(text=None):
    raw = read_raw_utf8(ADR) if text is None else text
    start = raw.index("```yaml\nopenapi: 3.1.0\n") + len("```yaml\n")
    return raw[start : raw.index("\n```\n", start)]


def adr_fragment():
    return yaml.safe_load(adr_fragment_text())


def beyond_the_fragment(contract_text, fragment_text):
    """What keeps `contract_text` from being `fragment_text` with PACKAGING and DOCUMENTED applied.

    Each edit must find its fragment text exactly once and its contract text exactly once; once
    every edit is applied, the two must be the same bytes. Empty when they are.
    """
    problems, expected = [], fragment_text
    edits = [(name, *edit) for name, edit in PACKAGING.items()]
    edits += [(name, *edit) for name, pair in DOCUMENTED.items() for edit in pair]
    for name, old, new in edits:
        if expected.count(old) != 1:
            problems.append(f"{name}: not in the ADR's fragment as accepted")
            continue
        if contract_text.count(new) != 1:
            problems.append(f"{name}: not in the contract")
        expected = expected.replace(old, new)
    if expected != contract_text:
        mine, wanted = contract_text.split("\n"), expected.split("\n")
        line = next(
            (n for n, (a, b) in enumerate(zip(mine, wanted, strict=False), 1) if a != b),
            min(len(mine), len(wanted)) + 1,
        )
        problems.append(f"another difference, from contract line {line}")
    return problems


def deviations(mine, theirs, pointer=""):
    """The JSON pointers at which `mine` and `theirs` differ, sorted."""
    if not (isinstance(mine, dict) and isinstance(theirs, dict)):
        return [] if mine == theirs else [pointer]
    found = []
    for key in sorted(set(mine) | set(theirs), key=str):
        part = str(key).replace("~", "~0").replace("/", "~1")
        if key not in mine or key not in theirs:
            found.append(f"{pointer}/{part}")
        else:
            found += deviations(mine[key], theirs[key], f"{pointer}/{part}")
    return sorted(found)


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


ADR_ALLOWED_STATUS = re.compile(rb"^\*\*Status:\*\* (?:Accepted|Superseded by (?:SRV-)?ADR-\d{4})$")


def verify_adr_identity(raw: bytes) -> None:
    lines = raw.split(b"\n")
    matches = [n for n, line in enumerate(lines) if line.startswith(b"**Status:**")]
    assert len(matches) == 1, "ADR-0027 must keep a single Status line"
    status = matches[0]
    assert ADR_ALLOWED_STATUS.fullmatch(lines[status]), (
        "an Accepted ADR may only keep Accepted or transition to Superseded by ADR-nnnn "
        "(docs/adr/README.md)"
    )
    lines[status] = b"**Status:**"
    digest = hashlib.sha256(b"\n".join(lines)).hexdigest()
    assert digest == ADR_AS_ACCEPTED, (
        "ADR-0027 changed after acceptance; an Accepted ADR changes only its Status, and a new "
        "decision is a new ADR (docs/adr/README.md)"
    )


def test_the_adr_is_the_record_as_accepted():
    verify_adr_identity(ADR.read_bytes())


@pytest.mark.parametrize(
    ("mutation", "should_pass"),
    [
        ("bare-cr-line-ending", False),
        ("status-proposed", False),
        ("superseded-by-adr", True),
    ],
)
def test_adr_identity_mutations(mutation, should_pass):
    raw = ADR.read_bytes()
    if mutation == "bare-cr-line-ending":
        candidate = raw.replace(b"openapi: 3.1.0\n", b"openapi: 3.1.0\r", 1)
    elif mutation == "status-proposed":
        candidate = raw.replace(b"**Status:** Accepted\n", b"**Status:** Proposed\n", 1)
    else:
        candidate = raw.replace(
            b"**Status:** Accepted\n", b"**Status:** Superseded by ADR-0099\n", 1
        )
    assert candidate != raw
    if should_pass:
        verify_adr_identity(candidate)
    else:
        with pytest.raises(AssertionError):
            verify_adr_identity(candidate)


def test_the_contract_is_the_fragment_with_exactly_the_two_documented_differences():
    assert list(DOCUMENTED) == ["cache-control-required", "account-not-ready-sign-out-margin"]
    contract_text = read_raw_utf8(CONTRACT)
    assert beyond_the_fragment(contract_text, adr_fragment_text() + "\n") == []


def test_the_parsed_contract_differs_from_the_fragment_only_where_documented():
    assert deviations(load(CONTRACT), adr_fragment()) == DEVIATIONS


@pytest.mark.parametrize(
    ("mutation", "expected"),
    [
        ("bare-cr-line-ending", ["another difference, from contract line 1"]),
        ("third-difference", ["another difference, from contract line 159"]),
        ("third-difference-in-a-note", ["another difference, from contract line 58"]),
        (
            "cache-control-gone",
            [
                "cache-control-required: not in the contract",
                "another difference, from contract line 43",
            ],
        ),
        (
            "margin-description-gone",
            [
                "account-not-ready-sign-out-margin: not in the contract",
                "another difference, from contract line 150",
            ],
        ),
        (
            "margin-note-gone",
            [
                "account-not-ready-sign-out-margin: not in the contract",
                "another difference, from contract line 60",
            ],
        ),
        ("adr-fragment-edited", ["cache-control-required: not in the ADR's fragment as accepted"]),
    ],
)
def test_any_other_difference_or_a_lost_one_is_named(mutation, expected):
    contract, fragment = read_raw_utf8(CONTRACT), adr_fragment_text() + "\n"
    (cache_control,), (description, note) = DOCUMENTED.values()
    if mutation == "bare-cr-line-ending":
        contract = contract.replace("openapi: 3.1.0\n", "openapi: 3.1.0\r", 1)
    elif mutation == "third-difference":
        # One byte in what the ADR states and the contract keeps: Retry-After's minimum 1 becomes 2.
        retry_after = "Retry-After: {required: true, schema: {type: integer, minimum: "
        contract = contract.replace(f"{retry_after}1}}", f"{retry_after}2}}")
    elif mutation == "third-difference-in-a-note":
        contract = contract.replace("# unauthenticated: one answer", "# unauthenticated: an answer")
    elif mutation == "cache-control-gone":
        contract = contract.replace(cache_control[1], cache_control[0])
    elif mutation == "margin-description-gone":
        contract = contract.replace(description[1], description[0])
    elif mutation == "margin-note-gone":
        contract = contract.replace(note[1], note[0])
    else:
        # The round-2 edit of the accepted fragment: the ADR is not edited after acceptance.
        fragment = fragment.replace(cache_control[0], cache_control[1])
    assert beyond_the_fragment(contract, fragment) == expected


def test_the_servers_are_the_adrs_client_api_origin():
    (server,) = load(CONTRACT)["servers"]
    assert server["url"] == "https://{client_api_host}"
    assert set(server["variables"]) == {"client_api_host"}


def test_the_paths_are_the_adrs_full_paths_and_operations():
    contract = load(CONTRACT)
    assert set(contract["paths"]) == {EXCHANGE, SIGN_OUT}
    assert all(set(item) == {"post"} for item in contract["paths"].values())
    assert contract["paths"][EXCHANGE]["post"]["operationId"] == "exchangeMatrixSession"
    assert contract["paths"][SIGN_OUT]["post"]["operationId"] == "signOutMatrixDevices"
    assert contract["openapi"] == "3.1.0"
    assert contract["info"]["version"] == "1.0.0"


def test_the_session_answer_requires_cache_control_no_store():
    adr = plain(ADR.read_text(encoding="utf-8"))
    assert "reduced to the contract's fields, with `Cache-Control: no-store`" in adr
    ok = load(CONTRACT)["paths"][EXCHANGE]["post"]["responses"]["200"]
    assert ok["headers"]["Cache-Control"] == {"required": True, "schema": {"const": "no-store"}}


def test_account_not_ready_states_both_retry_after_cases():
    adr = plain(ADR.read_text(encoding="utf-8"))
    assert f"`Retry-After` is `{SIGN_OUT_FORMULA}` seconds" in adr
    assert (
        "Refuses when `iat` is not later than the sign-out watermark of `device_id` plus 30 s"
        in adr
    )
    source = CONTRACT.read_text(encoding="utf-8")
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
