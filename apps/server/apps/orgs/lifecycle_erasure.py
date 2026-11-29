"""Operator-only erasure adapter selection; unknown provider state stays held."""

from dataclasses import replace

from django.conf import settings

from apps.orgs.erasure_services import ErasureAdapter
from apps.orgs.object_erasure import ObjectWorkspaceErasureAdapter


def configured_adapters(*, deadline: float | None = None) -> dict[str, ErasureAdapter]:
    # Qualified replica, private-volume and identity-provider verifiers are explicit
    # trusted operator configuration. Never manufacture a receipt from missing settings.
    adapters: dict[str, ErasureAdapter] = dict(
        getattr(settings, "KODERA_WORKSPACE_ERASURE_ADAPTERS", {})
    )
    objects = adapters.get("objects")
    if deadline is not None and isinstance(objects, ObjectWorkspaceErasureAdapter):
        adapters["objects"] = replace(
            objects, deadline=min(deadline, objects.deadline or float("inf"))
        )
    socket = getattr(settings, "KODERA_MEDIA_GATEWAY_SOCKET", None)
    if socket and "objects" not in adapters:
        adapters["objects"] = ObjectWorkspaceErasureAdapter(
            socket_path=socket,
            deadline=deadline,
            upload_drain=getattr(settings, "KODERA_OBJECT_UPLOAD_DRAIN_VERIFIER", None),
            replicas=getattr(settings, "KODERA_OBJECT_REPLICA_ABSENCE_VERIFIER", None),
        )
    url = getattr(settings, "KODERA_SYNAPSE_URL", None)
    token = getattr(settings, "KODERA_SYNAPSE_ADMIN_TOKEN", None)
    server = getattr(settings, "KODERA_SYNAPSE_SERVER_NAME", "")
    issuer = getattr(settings, "KODERA_DEFAULT_COMMUNITY_ISSUER", "")
    if url and token and server and issuer and "matrix" not in adapters:
        from apps.orgs.matrix_erasure import MatrixWorkspaceErasureAdapter

        try:
            from tenant_agent.synapse import Synapse
        except ModuleNotFoundError:
            return adapters

        adapters["matrix"] = MatrixWorkspaceErasureAdapter(
            Synapse(url, token, server, timeout=2.0), issuer, deadline=deadline
        )
    return adapters
