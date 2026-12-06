"""Current channel roles govern both HTTP admission and the signed relay write."""

# ruff: noqa: S101
from uuid import uuid4

import pytest
from customer_http_fixtures import http_signer as http_signer
from test_access_tokens import frozen_clock as frozen_clock
from test_e2ee_relay import admit_peer, b64, operation, relay as relay
from test_e2ee_relay_http import adapter as adapter, http as http, post, send
from workspace_safety.test_moderation import world as world

from apps.confidential.models import RelayOperation
from apps.e2ee import services
from apps.e2ee.models import Envelope, KeyPackage, Participant, Room
from apps.workspaces.channel_access import may_perform, permits_channel_post, resolve
from apps.workspaces.models import (
    Channel,
    ResourcePolicyRule,
    WorkspaceChannelRoleOverride,
    WorkspaceMemberRole,
    WorkspaceRole,
)

pytestmark = [pytest.mark.django_db(transaction=True), pytest.mark.usefixtures("adapter")]


def assign_override(channel, member, effect):
    role = WorkspaceRole.objects.create(
        workspace=channel.workspace,
        organisation_id=member.organisation_id,
        name=effect,
        slug=effect,
    )
    WorkspaceChannelRoleOverride.objects.create(
        workspace=channel.workspace, channel=channel, role=role, **{effect: ["message.post"]}
    )
    return WorkspaceMemberRole.objects.create(
        workspace=channel.workspace, membership=member, role=role
    )


@pytest.mark.parametrize(
    ("action", "effect", "route", "index", "success"),
    [
        ("create-room", services.create_room, "rooms", 1, 201),
        ("claim-key-package", services.claim_package, "key-packages/claims", 1, 200),
        ("send-application", services.send_application, "envelopes", 3, 201),
        ("commit-epoch", services.commit_epoch, "commits", 3, 201),
        ("retire-room-device", services.retire_device, "participants/retire", 1, 200),
    ],
)
def test_removing_denying_role_restores_each_write(
    relay, http, action, effect, route, index, success
):
    org, workspace, members, tokens, _, devices, room_id, signed = relay
    room = Room.objects.get(pk=room_id)
    channel = room.channel
    body = {"deviceId": str(devices[index])}
    room_operation = action != "create-room"
    if room_operation:
        admit_peer(relay, index=index)
        body["epoch"] = 1
        route = f"rooms/{room_id}/{route}"
        if action in {"commit-epoch", "send-application"}:
            body["ciphertext"] = b64(bytes(32))
            if action == "commit-epoch":
                body["deviceIds"] = [str(devices[0]), str(devices[index])]
        elif action == "claim-key-package":
            operation(relay, "publish_package", 2, {"keyPackage": b64(bytes(32))})
            body["targetDeviceId"] = str(devices[2])
        else:
            body["targetDeviceId"] = str(devices[0])
    else:
        channel = Channel.objects.create(
            workspace=workspace,
            kind="text",
            name="New relay",
            position=1,
            lifecycle="active",
            room_state="ready",
            is_confidential=True,
        )
        body.update(channelId=str(channel.id), algorithm="io.kodera.mls.v1")

    role = assign_override(channel, members[index], "deny")
    room.refresh_from_db()
    before = (room.epoch, room.head_sequence, room.rekey_required)
    envelopes = Envelope.objects.filter(room=room).count()
    key = str(uuid4())

    def request():
        return post(relay, http, action, route, body, index=index, room=room_operation, key=key)

    assert request().status_code == 403
    # The effect rechecks current authority even when called after HTTP admission.
    with pytest.raises(services.RefusalError) as refusal:
        effect(
            verified=tokens[index],
            organisation_id=org.id,
            request_id=key,
            body=signed(index, action, body, room_id if room_operation else None),
            **({"room_id": room_id} if room_operation else {}),
        )
    assert refusal.value.status == 403
    assert Envelope.objects.filter(room=room).count() == envelopes
    room.refresh_from_db()
    assert (room.epoch, room.head_sequence, room.rekey_required) == before
    assert not KeyPackage.objects.filter(device_id=devices[2], claimed_at__isnull=False).exists()
    assert not Participant.objects.filter(left_epoch__isnull=False).exists()
    assert Room.objects.count() == 1
    role.delete()
    if action in {"claim-key-package", "commit-epoch"}:
        # A refusal is final for its signed request: the same key stays refused, and the
        # client retries under a new key (and, for a commit, new signed bytes).
        assert RelayOperation.objects.filter(
            device_id=devices[index], room_id=room_id, refusal_status=403
        ).exists()
        assert request().status_code == 403
        key = str(uuid4())
        if action == "commit-epoch":
            body["ciphertext"] = b64(bytes(31) + b"\x01")
    response = request()
    assert response.status_code == success, response.content


@pytest.mark.parametrize("index", [1, 3], ids=["org-admin", "org-member"])
@pytest.mark.parametrize("policy_deny", [False, True])
@pytest.mark.parametrize("allow,deny", [(False, False), (False, True), (True, False), (True, True)])
def test_application_matches_channel_capability(relay, http, index, policy_deny, allow, deny):
    org, _, members, _, _, _, room_id, _ = relay
    admit_peer(relay, index=index)
    channel = Room.objects.get(pk=room_id).channel
    member = members[index]
    if policy_deny:
        ResourcePolicyRule.objects.create(
            policy=channel.workspace.default_policy,
            kind="deny_capability",
            capability="message.post",
        )
    if allow:
        assign_override(channel, member, "allow")
    if deny:
        assign_override(channel, member, "deny")
    actor = dict(
        organisation_id=org.id,
        membership_id=member.id,
        member_org_role=member.role,
        authority_revision=org.authority_revision,
    )
    allowed = may_perform(resolve(channel.id), action="message.post", **actor)
    assert allowed == (not deny and (not policy_deny or allow or member.role == "org_admin"))
    response = send(relay, http, index=index, epoch=1)
    assert response.status_code == (201 if allowed else 403), response.content
    assert Envelope.objects.filter(room_id=room_id, kind="application").count() == int(allowed)
    # Extension replay always honours explicit policy denials.
    assert permits_channel_post(channel_id=channel.id, **actor) == (allowed and not policy_deny)
