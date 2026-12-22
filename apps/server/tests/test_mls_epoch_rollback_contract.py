"""Contract tests for 0.71 <-> 0.78 MLS epoch rollback safety and monotonicity constraints."""

from __future__ import annotations

import importlib
import re

from django.db import models

from apps.confidential.models import MlsRoomEpoch


def test_mls_room_epoch_accepted_fails_closed_for_rolled_back_binaries() -> None:
    field = MlsRoomEpoch._meta.get_field("accepted")
    assert field.default is False, "MlsRoomEpoch.accepted Python default must fail closed (False)"
    db_default = getattr(field.db_default, "value", field.db_default)
    assert db_default is False, (
        "MlsRoomEpoch.accepted PostgreSQL db_default must fail closed (False) "
        "so rolled-back pre-0004/0.71 binaries cannot insert accepted=True rows"
    )


def test_mls_room_epoch_uniqueness_and_nonnegative_constraints_exist() -> None:
    by_name = {c.name: c for c in MlsRoomEpoch._meta.constraints}
    unique = by_name.get("mls_room_epoch_unique")
    assert isinstance(unique, models.UniqueConstraint)
    assert tuple(unique.fields) == ("room", "epoch")
    assert "mls_epoch_nonnegative" in by_name


def test_migration_0006_uses_symmetric_timeouts_and_atomic_transaction() -> None:
    mod = importlib.import_module(
        "apps.confidential.migrations.0006_mlsroomepoch_accepted_db_default"
    )
    migration_cls = mod.Migration
    assert getattr(migration_cls, "atomic", True) is True
    ops = migration_cls.operations
    assert len(ops) >= 3
    forward_sql = str(getattr(ops[0], "sql", ""))
    reverse_sql = str(getattr(ops[-1], "reverse_sql", ""))
    assert forward_sql == reverse_sql, "forward and reverse migration timeouts must be symmetric"
    lock_m = re.search(r"lock_timeout\s*=\s*'([^']+)'", forward_sql)
    stmt_m = re.search(r"statement_timeout\s*=\s*'([^']+)'", forward_sql)
    assert lock_m and lock_m.group(1) not in {"0", "0ms", "0s"}, "lock_timeout must be non-zero"
    assert stmt_m and stmt_m.group(1) not in {"0", "0ms", "0s"}, (
        "statement_timeout must be non-zero"
    )
