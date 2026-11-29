"""Workspace-owned channel projections for activity and erasure qualification."""

from dataclasses import dataclass
from uuid import UUID

from django.db.models import Q

from .models import Channel, PartnerChannelAgreement


def workspace_has_channels(organisation_id: UUID) -> bool:
    return Channel.objects.filter(workspace__organisation_id=organisation_id).exists()


def channel_room_binding(channel_id: UUID) -> tuple[UUID, str] | None:
    return (
        Channel.objects.filter(pk=channel_id)
        .values_list("workspace__organisation_id", "matrix_room_id")
        .first()
    )


def has_conflicting_partner_room(*, channel_id: UUID, room_id: str) -> bool:
    return (
        PartnerChannelAgreement.objects.filter(channel_id=channel_id)
        .exclude(matrix_room_id=room_id)
        .exists()
    )


@dataclass(frozen=True, slots=True)
class ActivityChannel:
    organisation_id: UUID
    has_room_binding: bool


def activity_channel(*, channel_id: str, room_id: str) -> ActivityChannel | None:
    """Resolve an active channel and reject contradictory durable room bindings."""
    channel = None
    if channel_id:
        try:
            channel = Channel.objects.filter(pk=UUID(channel_id)).first()
        except ValueError:
            return None
        if channel is None:
            return None
    else:
        agreement = PartnerChannelAgreement.objects.filter(matrix_room_id=room_id).first()
        if agreement:
            channel = Channel.objects.filter(pk=agreement.channel_id).first()
    if channel is None or channel.lifecycle != Channel.Lifecycle.ACTIVE:
        return None
    agreements = PartnerChannelAgreement.objects.filter(
        Q(channel_id=channel.id) | Q(partner_channel_id=channel.id)
    )
    if (channel.matrix_room_id and channel.matrix_room_id != room_id) or agreements.exclude(
        matrix_room_id=room_id
    ).exists():
        return None
    return ActivityChannel(
        channel.workspace.organisation_id, bool(channel.matrix_room_id) or agreements.exists()
    )
