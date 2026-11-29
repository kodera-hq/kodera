"""Delivery outcomes used to qualify workspace inactivity notices."""

from collections.abc import Sequence
from dataclasses import dataclass
from datetime import datetime

from .models import OutboxDelivery


@dataclass(frozen=True, slots=True)
class WarningDelivery:
    status: str
    finished_at: datetime | None


def warning_delivery_outcomes(delivery_ids: Sequence[str]) -> tuple[WarningDelivery, ...]:
    return tuple(
        WarningDelivery(*row)
        for row in OutboxDelivery.objects.filter(pk__in=delivery_ids).values_list(
            "status", "finished_at"
        )
    )
