"""Coalesce authenticated workspace writes to one activity update per hour."""

from datetime import timedelta
from uuid import UUID

from django.db import connection

COALESCE_INTERVAL = timedelta(hours=1)


def touch_workspace_activity(organisation_id: UUID) -> None:
    with connection.cursor() as cursor:
        cursor.execute(
            "INSERT INTO orgs_workspaceactivity (organisation_id, last_activity_at, updated_at) "
            "SELECT %s, clock_timestamp(), clock_timestamp() "
            "WHERE EXISTS (SELECT 1 FROM orgs_organisation WHERE id=%s AND state='active' AND deleted_at IS NULL) "
            "AND NOT EXISTS (SELECT 1 FROM orgs_privacyerasure WHERE organisation_reference=%s) "
            "ON CONFLICT (organisation_id) DO UPDATE SET "
            "last_activity_at = clock_timestamp(), updated_at = clock_timestamp() "
            "WHERE orgs_workspaceactivity.last_activity_at < clock_timestamp() - interval '1 hour'",
            [organisation_id, organisation_id, organisation_id],
        )


def touch_matrix_workspace_activity(
    credential_org: UUID, *, channel_id: str, room_id: str, organisation_id: str = ""
) -> None:
    """Credit only a resolved channel served by the authenticated homeserver authority."""
    from apps.orgs.models import Organisation
    from apps.workspaces.lifecycle_queries import activity_channel

    if not room_id:
        return
    channel = activity_channel(channel_id=channel_id, room_id=room_id)
    if channel is None:
        return
    target = Organisation.objects.get(pk=channel.organisation_id)
    authority = Organisation.objects.filter(pk=credential_org).first()
    if authority is None:
        return
    canonical_host = (
        authority.is_default_community
        and target.shared_realm
        and target.issuer == authority.issuer
        and target.realm == authority.realm
    )
    if organisation_id and organisation_id != str(target.id):
        return
    # Without a Core room mapping, require the owning authority or canonical host.
    if not channel.has_room_binding and target.id != authority.id and not canonical_host:
        return
    if target.id == authority.id or canonical_host:
        touch_workspace_activity(target.id)
