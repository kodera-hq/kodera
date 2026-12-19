"""Contract parity between persisted notification kinds and Core OpenAPI."""

from functools import partial
from pathlib import Path

import yaml

from apps.notifications.models import NOTIFICATION_KINDS

_load_yaml = partial(yaml.load, Loader=getattr(yaml, "CSafeLoader", yaml.SafeLoader))
ROOT = Path(__file__).resolve().parents[1]
REPO_ROOT = ROOT.parents[1]


def test_notification_kind_enum_matches_server_model():
    for rel_path in (
        ROOT / "contracts/core-api.openapi.yaml",
        REPO_ROOT / "packages/api-contract/core-api.openapi.yaml",
    ):
        contract = _load_yaml(rel_path.read_text(encoding="utf-8"))
        enum_values = contract["components"]["schemas"]["Notification"]["properties"]["kind"]["enum"]
        assert len(enum_values) == len(set(enum_values)), (
            f"{rel_path}: Notification.kind enum contains duplicates"
        )
        assert tuple(enum_values) == NOTIFICATION_KINDS
        assert "reminder" in enum_values
