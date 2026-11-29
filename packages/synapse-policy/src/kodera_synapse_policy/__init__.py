"""Keep a Kodera instance's rooms under the control plane's policy.

Kodera's control plane decides who is in which channel room and the tenant agent's
administrative account applies it (ADR-0018). Synapse's client API is open to any Matrix
client a member signs in with, so this module refuses what would route around that:

- room creation, except a bounded private direct message between local users, and except by the agent;
- invites, except the bounded set a member's direct message is created with, except by a joined member of
  a room whose ``io.kodera.room.policy`` sets ``allow_member_invites: true`` (for local users, or
  federated users when ``allow_federated_invites: true`` is also set), and except by the agent;
- invites by e-mail or phone (third-party identifiers) and room aliases, except by the agent;
- publishing any room to the directory;
- end-to-end encryption in ordinary rooms; only an agent-authored immutable confidential
  room marker and matching initial encryption admit bounded ciphertext envelopes, while
  cleartext timeline payloads and custom state are refused in those rooms;
- turning a room public: a join rule other than ``invite``, a world-readable history,
  aliases, server ACLs, room upgrades and space links, unless the agent sends them;
- Kodera's own room state, whatever the room's power levels: a room's policy
  (``io.kodera.room.policy``) from anyone but the agent, and its audio occupancy
  (``io.kodera.room.occupancy``) from anyone but the agent and the room-access service. In a
  direct message its creator holds every power level, so levels alone do not keep a member from
  declaring their own room an audio channel.

The agent's additive read_only/audience/members/exempt policy also protects announcement
posting and private-room membership when a room's power levels are accidentally permissive.
"""

from __future__ import annotations

from collections.abc import Mapping
import re
from typing import Any

from synapse.module_api import NOT_SPAM, ModuleApi
from synapse.module_api.errors import Codes, ConfigError, SynapseError

from .confidential import (
    CONFIDENTIAL,
    event_allowed,
    requested_algorithm,
    valid_initial_encryption,
)
from .federation import MODE, acl, acl_matches, creation_mode, server_list

__version__ = "0.1.8"

DM_INVITEES = "io.kodera.dm.invitees"
MAX_DM_INVITEES = 8
ALLOWED_DM_CREATION_KEYS = frozenset({MODE, DM_INVITEES, "m.federate"})
# State a member may never send, whatever its content.
LOCKED_STATE = frozenset(
    {
        "m.room.aliases",
        "m.room.canonical_alias",
        "m.room.server_acl",
        "m.room.third_party_invite",
        "m.room.tombstone",
        "m.space.child",
        "m.space.parent",
        "io.kodera.room.policy",
        "m.call.member",
        "org.matrix.msc3401.call.member",
        "org.matrix.msc4143.rtc.member",
    }
)
# Written by the room-access service (and the agent) only; `room_access_user_id` names it.
OCCUPANCY = "io.kodera.room.occupancy"
# Events that put end-to-end encryption in a room: the state that turns it on, and ciphertext. A
# client can post ``m.room.encrypted`` in a room where encryption is off, with the keys shared by
# to-device message, so refusing the state event alone would not keep a room in the clear.
ENCRYPTION = frozenset({"m.room.encryption", "m.room.encrypted"})
AI_LOCALPART_PREFIXES = (
    "@kodera-ai",
    "@kodera_ai",
    "@_kodera_ai",
    "@ai-",
    "@ai_",
    "@bot-",
    "@bot_",
    "@agent-",
    "@agent_",
    "@_agent_",
    "@livekit-agent",
)
AI_LOCALPART_SUFFIXES = ("-bot", "_bot", "-agent", "_agent")


from .authority import Authority, EventView, guest_request, public_request, valid_origin


class KoderaPolicy:
    def __init__(self, config: dict[str, Any], api: ModuleApi) -> None:
        self._agent = config["agent_user_id"]
        self._room_access = config.get("room_access_user_id")
        self._trusted_services = frozenset(
            entry.strip().lower()
            for entry in (self._agent, self._room_access)
            if isinstance(entry, str) and entry.strip()
        )
        self._ai_users = frozenset(
            entry.strip().lower()
            for entry in config.get("ai_user_ids", ())
            if isinstance(entry, str) and entry.strip()
        )
        self._authority = Authority(api, config["core_authority_origin"], config["core_authority_token"], self._agent) if config.get("core_authority_origin") else None
        self._api = api
        self._server = self._agent.partition(":")[2]
        self._federation_servers = frozenset(config.get("federation_domain_allowlist", ()))
        self._federation_mode = config.get("federation_mode", "partner" if self._federation_servers else "closed")
        api.register_spam_checker_callbacks(
            user_may_create_room=self.user_may_create_room,
            user_may_invite=self.user_may_invite,
            user_may_join_room=self.user_may_join_room,
            user_may_send_3pid_invite=self.user_may_send_3pid_invite,
            user_may_create_room_alias=self.user_may_create_room_alias,
            user_may_publish_room=self.user_may_publish_room,
            check_event_for_spam=self.check_event_for_spam,
        )
        api.register_third_party_rules_callbacks(
            check_event_allowed=self.check_event_allowed, on_create_room=self.on_create_room
        )
        if hasattr(api, "register_web_resource"):
            resource = _make_dm_member_resource(self)
            if resource is not None:
                api.register_web_resource("/_synapse/client/kodera/v1/dm_member", resource)
            scope = _make_scope_resource(self)
            if scope is not None:
                api.register_web_resource("/_synapse/client/kodera/v1/request_scope", scope)

    @staticmethod
    def parse_config(config: dict[str, Any]) -> dict[str, Any]:
        agent = config.get("agent_user_id") if isinstance(config, dict) else None
        if not isinstance(agent, str) or not agent.startswith("@") or ":" not in agent:
            raise ConfigError("agent_user_id must be a full Matrix user ID, such as @agent:example.org")
        # Optional: without it, nobody but the agent writes occupancy.
        room_access = config.get("room_access_user_id")
        if room_access is not None and (
            not isinstance(room_access, str) or not room_access.startswith("@") or ":" not in room_access
        ):
            raise ConfigError("room_access_user_id must be a full Matrix user ID, such as @rooms:example.org")
        ai_users = config.get("ai_user_ids", [])
        reserved_ids = {
            entry.strip().lower()
            for entry in (agent, room_access)
            if isinstance(entry, str) and entry.strip()
        }
        if (
            not isinstance(ai_users, list)
            or len(ai_users) > 32
            or not all(isinstance(entry, str) and _is_valid_user_id(entry.strip()) for entry in ai_users)
            or len({entry.strip().lower() for entry in ai_users}) != len(ai_users)
            or any(entry.strip().lower() in reserved_ids for entry in ai_users)
        ):
            raise ConfigError("ai_user_ids must list at most 32 distinct valid Matrix user IDs")
        normalized_ai_users = [entry.strip().lower() for entry in ai_users]
        servers = server_list(config.get("federation_domain_allowlist", []), empty=True)
        if servers is None or agent.partition(":")[2] in (servers or ()):
            raise ConfigError("federation_domain_allowlist must list at most 32 distinct public homeserver names without ports or wildcards")
        parsed: dict[str, Any] = {
            "agent_user_id": agent,
            "room_access_user_id": room_access,
            "federation_domain_allowlist": list(servers),
        }
        if "ai_user_ids" in config:
            parsed["ai_user_ids"] = normalized_ai_users
        if "federation_mode" in config:
            mode = config["federation_mode"]
            if mode not in ("closed", "partner", "open") or (mode in ("closed", "open") and servers):
                raise ConfigError("federation_mode must be closed, partner or open; only partner accepts a global allowlist")
            if mode == "partner" and not servers:
                raise ConfigError("partner federation_mode requires a nonempty global allowlist")
            parsed["federation_mode"] = mode
        governance = config.get("channel_governance_enabled", False)
        if type(governance) is not bool:
            raise ConfigError("channel_governance_enabled must be a boolean")
        mode = parsed.get("federation_mode", "partner" if servers else "closed")
        origin, token = config.get("core_authority_origin"), config.get("core_authority_token")
        if (governance or mode == "partner") and not origin:
            raise ConfigError("Channel governance and partner federation require Core authority")
        parsed["channel_governance_enabled"] = governance
        if origin is not None or token is not None:
            if not valid_origin(origin) or not isinstance(token, str) or not token or any(c.isspace() for c in token):
                raise ConfigError("Core authority requires an HTTPS origin and a nonempty credential")
            parsed.update(core_authority_origin=origin, core_authority_token=token)
        return parsed

    async def user_may_create_room(
        self, user_id: str, room_config: dict[str, Any] | None = None
    ) -> Any:
        if not await self._live_allows(user_id, "", "create"):
            return Codes.FORBIDDEN
        # Initial state never reaches the spam callback. Only a trusted explicit
        # confidential-room request may include the matching initial encryption.
        if room_config is not None and _asks_for_encryption(room_config) and not (user_id == self._agent and valid_initial_encryption(room_config)):
            return Codes.FORBIDDEN
        if user_id == self._agent:
            return NOT_SPAM
        # on_create_room runs before this callback in the pinned Synapse. It validates the raw
        # member request before injecting the local ACL. Project only that exact injected state
        # for the second DM check; a client-supplied ACL is refused by the raw creation hook.
        if isinstance(room_config, dict):
            creation = room_config.get("creation_content")
            injected = [{"type": "m.room.server_acl", "state_key": "", "content": acl(self._server)}]
            if (
                isinstance(creation, dict)
                and creation_mode(creation) == "internal"
                and creation.get(DM_INVITEES) == room_config.get("invite")
                and creation.get("io.kodera.room.initial_partner_servers") == []
                and room_config.get("initial_state") == injected
            ):
                room_config = {
                    **room_config,
                    "initial_state": [],
                    "creation_content": {
                        k: v
                        for k, v in creation.items()
                        if k != "io.kodera.room.initial_partner_servers"
                    },
                }
        # Synapse before 1.132 passes no room_config: nothing tells a direct message apart.
        if room_config is None or not self._is_direct_message(user_id, room_config):
            return Codes.FORBIDDEN
        if not await self._active_dm_users(user_id, *room_config["invite"]):
            return Codes.FORBIDDEN
        return NOT_SPAM

    def _is_ai_user(self, user_id: Any) -> bool:
        if not isinstance(user_id, str):
            return False
        normalized = user_id.strip().lower()
        if normalized in self._trusted_services:
            return False
        local = normalized.partition(":")[0]
        return (
            normalized in self._ai_users
            or local.startswith(AI_LOCALPART_PREFIXES)
            or local.endswith(AI_LOCALPART_SUFFIXES)
        )

    def _ai_room_allowed(self, state: Any) -> bool:
        create = state.get(("m.room.create", "")) if isinstance(state, Mapping) else None
        creation = getattr(create, "content", {}) if create is not None else None
        if (
            getattr(create, "sender", None) != self._agent
            or not isinstance(creation, Mapping)
            or CONFIDENTIAL in creation
            or ("m.room.encryption", "") in state
            or (CONFIDENTIAL, "") in state
        ):
            return False
        policy_event = state.get(("io.kodera.room.policy", ""))
        policy_content = getattr(policy_event, "content", None)
        if (
            getattr(policy_event, "sender", None) != self._agent
            or not isinstance(policy_content, Mapping)
            or policy_content.get("archived", False) is not False
            or policy_content.get(CONFIDENTIAL) not in (None, False)
            or policy_content.get("ai_enabled") is not True
        ):
            return False
        return not _has_governance(policy_content) or self._governance_valid(policy_event)

    def _is_direct_message(self, creator: str, config: dict[str, Any]) -> bool:
        invite = config.get("invite")
        if config.get("is_direct") is not True or not isinstance(invite, list) or not 1 <= len(invite) <= MAX_DM_INVITEES:
            return False
        if creator == self._room_access or not _is_valid_user_id(creator) or not self._api.is_mine(creator):
            return False
        if self._is_ai_user(creator) or any(self._is_ai_user(invitee) for invitee in invite):
            return False
        if not all(
            _is_valid_user_id(invitee) and invitee != creator and self._api.is_mine(invitee)
            and invitee not in {self._agent, self._room_access}
            for invitee in invite
        ) or len(set(invite)) != len(invite):
            return False
        raw_creation = config.get("creation_content")
        if raw_creation is not None and not isinstance(raw_creation, Mapping):
            return False
        creation = raw_creation or {}
        return (
            not config.get("invite_3pid")
            and not config.get("room_alias_name")
            and not config.get("initial_state")
            and not config.get("power_level_content_override")
            and not config.get("additional_creators")
            and config.get("visibility") == "private"
            and config.get("preset") == "private_chat"
            and set(creation) <= ALLOWED_DM_CREATION_KEYS
            and type(creation.get("m.federate", False)) is bool
            and creation.get(MODE) in (None, "internal")
        )

    async def _active_dm_users(self, *users: str) -> bool:
        for user_id in users:
            info = await self._api.get_userinfo_by_id(user_id)
            if (
                info is None
                or getattr(info, "is_deactivated", True) is not False
                or getattr(info, "is_guest", True) is not False
                or getattr(info, "approved", True) is not True
                or getattr(info, "locked", False) is not False
                or getattr(info, "suspended", False) is not False
            ):
                return False
        return True

    async def on_create_room(self, requester: Any, request_content: dict[str, Any], is_requester_admin: bool) -> None:
        creator = requester.user.to_string()
        direct = creator != self._agent and self._is_direct_message(creator, request_content)
        if creator != self._agent and not direct:
            raise SynapseError(403, "Members may create only validated local direct messages", errcode=Codes.FORBIDDEN)
        creation = request_content.get("creation_content") or {}
        if not isinstance(creation, dict):
            raise SynapseError(403, "Room creation content must be an object", errcode=Codes.FORBIDDEN)
        if CONFIDENTIAL in creation and (creator != self._agent or not valid_initial_encryption(request_content)):
            raise SynapseError(403, "Confidential rooms require trusted immutable algorithm and matching initial encryption", errcode=Codes.FORBIDDEN)
        if _asks_for_encryption(request_content) and requested_algorithm(request_content) is None:
            raise SynapseError(403, "Ordinary rooms cannot enable encryption", errcode=Codes.FORBIDDEN)
        partner = creation.get(MODE) == "partner"
        initial = request_content.get("initial_state") or []
        if not isinstance(initial, list):
            raise SynapseError(403, "Room initial state must be a list", errcode=Codes.FORBIDDEN)
        policies = [item for item in initial if isinstance(item, dict) and item.get("type") == "io.kodera.room.policy" and item.get("state_key", "") == ""]
        partners: tuple[str, ...] = ()
        if partner:
            content = policies[0].get("content") if len(policies) == 1 else None
            partners = self._partner_content(content) or ()
            if creator != self._agent or not partners or creation.get("m.federate") is not True or request_content.get("preset") != "private_chat" or request_content.get("visibility", "private") != "private":
                raise SynapseError(403, "Partner federation requires an explicit trusted bounded room policy", errcode=Codes.FORBIDDEN)
        else:
            if creation.get(MODE) not in (None, "internal") or any(isinstance(item.get("content"), Mapping) and item["content"].get("allow_federated_invites") is True for item in policies):
                raise SynapseError(403, "Internal rooms cannot enable partner federation", errcode=Codes.FORBIDDEN)
        creation = dict(creation, **{"m.federate": partner, MODE: "partner" if partner else "internal"})
        creation["io.kodera.room.initial_partner_servers"] = list(partners)
        request_content["creation_content"] = creation
        expected = acl(self._server, partners)
        acls = [item for item in initial if isinstance(item, dict) and item.get("type") == "m.room.server_acl" and item.get("state_key", "") == ""]
        if len(acls) > 1 or (acls and acls[0].get("content") != expected):
            raise SynapseError(403, "Room server ACL must match its immutable federation mode", errcode=Codes.FORBIDDEN)
        if not acls:
            request_content["initial_state"] = [*initial, {"type": "m.room.server_acl", "state_key": "", "content": expected}]
        if direct:
            # Room creation state is immutable. Bind every sequential initial invite to
            # the validated request rather than a racy current membership count.
            creation = dict(request_content.get("creation_content") or {})
            creation[DM_INVITEES] = list(request_content["invite"])
            request_content["creation_content"] = creation

    async def user_may_invite(self, inviter: str, invitee: str, room_id: str) -> Any:
        if not await self._live_allows(inviter, room_id, "invite") or not await self._live_allows(invitee, room_id, "join"):
            return Codes.FORBIDDEN
        # The agent's audio-room reconciliation may invite the service before it exists.
        # Bind this exception to current, agent-authored audio policy; never to a DM/text room.
        if self._room_access is not None and inviter == self._agent and invitee == self._room_access and self._api.is_mine(invitee):
            state = await self._api.get_room_state(room_id)
            policy = state.get(("io.kodera.room.policy", ""))
            content = getattr(policy, "content", None)
            if (
                isinstance(content, Mapping)
                and _has_governance(content)
                and self._governance_valid(policy)
                and content.get("kind") == "audio"
                and content.get("archived", False) is False
                and invitee not in content.get("banned", ())
            ):
                return NOT_SPAM
            return Codes.FORBIDDEN
        if inviter == self._room_access or invitee in {self._agent, self._room_access}:
            return Codes.FORBIDDEN
        if not _is_valid_user_id(invitee):
            return Codes.FORBIDDEN
        if self._is_ai_user(inviter):
            return Codes.FORBIDDEN
        if self._is_ai_user(invitee):
            ai_state = await self._api.get_room_state(room_id)
            if not self._ai_room_allowed(ai_state):
                return Codes.FORBIDDEN
        if inviter == self._agent and self._api.is_mine(invitee):
            return NOT_SPAM
        state = await self._api.get_room_state(room_id)
        if not self._api.is_mine(invitee) and not self._partner_federation_allowed(state, invitee):
            return Codes.FORBIDDEN
        if inviter == self._agent:
            return NOT_SPAM
        policy_event = state.get(("io.kodera.room.policy", ""))
        policy_content = getattr(policy_event, "content", None)
        if _has_governance(policy_content):
            if not self._governance_valid(policy_event):
                return Codes.FORBIDDEN
            if policy_content.get("audience") == "listed" and (
                inviter not in policy_content["members"] or invitee not in policy_content["members"]
            ):
                return Codes.FORBIDDEN
        if isinstance(policy_content, Mapping) and policy_content.get("allow_member_invites") is True:
            policy_sender = getattr(policy_event, "sender", None)
            if policy_sender != self._agent:
                return Codes.FORBIDDEN
            if policy_content.get("archived", False) is not False:
                return Codes.FORBIDDEN
            banned = policy_content.get("banned", ())
            if inviter in banned or invitee in banned or _active_mute(policy_content, inviter):
                return Codes.FORBIDDEN
            if _membership_of(state.get(("m.room.member", inviter))) != "join":
                return Codes.FORBIDDEN
            if not self._api.is_mine(inviter) and not self._partner_federation_allowed(state, inviter):
                return Codes.FORBIDDEN
            local_users = [u for u in (inviter, invitee) if self._api.is_mine(u)]
            if local_users and not await self._active_dm_users(*local_users):
                return Codes.FORBIDDEN
            if "local_members" in policy_content:
                allowed_locals = policy_content["local_members"]
                if (self._api.is_mine(inviter) and inviter not in allowed_locals) or (
                    self._api.is_mine(invitee) and invitee not in allowed_locals
                ):
                    return Codes.FORBIDDEN
            create_event = state.get(("m.room.create", ""))
            federated_invites = policy_content.get("allow_federated_invites") is True
            partner_room = creation_mode(getattr(create_event, "content", None)) == "partner" or federated_invites
            if self._api.is_mine(invitee):
                return Codes.FORBIDDEN if partner_room else NOT_SPAM
            if federated_invites:
                return NOT_SPAM
            return Codes.FORBIDDEN
        if not self._api.is_mine(invitee) or not await self._active_dm_users(inviter, invitee):
            return Codes.FORBIDDEN
        # A new DM admits only its immutable creation-time invitees. Legacy DMs
        # without that marker retain their single first-invite boundary.
        create = state.get(("m.room.create", ""))
        creation_content = getattr(create, "content", {})
        if isinstance(creation_content, Mapping) and DM_INVITEES in creation_content:
            invitees = creation_content[DM_INVITEES]
            return NOT_SPAM if (
                create.sender == inviter
                and "additional_creators" not in creation_content
                and "predecessor" not in creation_content
                and "m.room.Predecessor" not in creation_content
                and self._is_direct_message(inviter, {
                    "is_direct": True, "invite": list(invitees) if isinstance(invitees, (list, tuple)) else invitees,
                    "preset": "private_chat", "visibility": "private"
                })
                and invitee in invitees
            ) else Codes.FORBIDDEN
        others = {key for (kind, key) in state if kind == "m.room.member"} - {inviter}
        if create is None or create.sender != inviter or others or not self._api.is_mine(invitee):
            return Codes.FORBIDDEN
        return NOT_SPAM

    async def user_may_join_room(self, user: str, room: str, is_invited: bool) -> Any:
        if not await self._live_allows(user, room, "join"):
            return Codes.FORBIDDEN
        if user == self._agent:
            return NOT_SPAM
        state = await self._api.get_room_state(room)
        state, guests = await self._guest_state(state, room, [user])
        create = state.get(("m.room.create", ""))
        creator = getattr(create, "sender", None)
        if not state or not isinstance(creator, str) or not self._api.is_mine(creator):
            return Codes.FORBIDDEN
        if self._is_ai_user(user) and not self._ai_room_allowed(state):
            return Codes.FORBIDDEN
        policy_event = state.get(("io.kodera.room.policy", ""))
        content = getattr(policy_event, "content", None)
        if not self._api.is_mine(user) and not self._partner_federation_allowed(state, user):
            return Codes.FORBIDDEN
        if self._api.is_mine(user) and user != self._room_access and user not in guests and not await self._active_dm_users(user):
            return Codes.FORBIDDEN
        if not _has_governance(content):
            return NOT_SPAM
        if not self._governance_valid(policy_event):
            return Codes.FORBIDDEN
        if user in content.get('banned', ()):
            return Codes.FORBIDDEN
        if content.get("archived", False) is not False:
            return Codes.FORBIDDEN
        if content["audience"] == "listed" and not (user == self._room_access and content.get("kind") == "audio") and user not in content["members"]:
            return Codes.FORBIDDEN
        if "local_members" in content and self._api.is_mine(user) and not (user == self._room_access and content.get("kind") == "audio") and user not in content["local_members"]:
            return Codes.FORBIDDEN
        return NOT_SPAM

    async def user_may_send_3pid_invite(
        self, inviter: str, medium: str, address: str, room_id: str
    ) -> Any:
        return NOT_SPAM if inviter == self._agent else Codes.FORBIDDEN

    async def user_may_create_room_alias(self, user_id: str, room_alias: Any) -> Any:
        return NOT_SPAM if user_id == self._agent else Codes.FORBIDDEN

    async def user_may_publish_room(self, user_id: str, room_id: str) -> Any:
        return Codes.FORBIDDEN

    async def dm_member_joined(
        self,
        requester_user_id: str | None,
        room_id: str,
        subject_user_id: str,
    ) -> bool:
        authorized = {self._agent, self._room_access} - {None}
        if requester_user_id is None or requester_user_id not in authorized:
            raise SynapseError(
                403,
                "Only room-access or the tenant agent may inspect DM membership",
                errcode=Codes.FORBIDDEN,
            )
        if not _is_valid_room_id(room_id):
            return False
        if (
            not _is_valid_user_id(subject_user_id)
            or not self._api.is_mine(subject_user_id)
            or subject_user_id in {self._agent, self._room_access}
        ):
            return False
        if self._is_ai_user(subject_user_id):
            return False
        state = await self._api.get_room_state(
            room_id,
            [
                ("m.room.create", ""),
                ("io.kodera.room.policy", ""),
                ("m.room.member", subject_user_id),
            ],
        )
        create = state.get(("m.room.create", ""))
        creator = getattr(create, "sender", None)
        if (
            not isinstance(creator, str)
            or not _is_valid_user_id(creator)
            or creator in {self._agent, self._room_access}
        ):
            return False
        policy_entry = state.get(("io.kodera.room.policy", ""))
        if policy_entry is not None and getattr(policy_entry, "sender", None) == self._agent:
            return False
        return bool(
            _membership_of(state.get(("m.room.member", subject_user_id))) == "join"
            and await self._active_dm_users(subject_user_id)
        )

    async def check_event_allowed(self, event: Any, state_events: Any) -> tuple[bool, dict | None]:
        if not await self._live_event(event):
            return False, None
        # Synapse asks this of every event it creates, with no admin exemption: a room's initial
        # state, encryption a server setting forces on at creation, the state an upgrade copies,
        # and every timeline event, ciphertext included.
        event, state_events = await self._trusted_partner_view(state_events, getattr(event, "room_id", ""), event)
        state_events, _ = await self._guest_state(state_events, getattr(event, "room_id", ""), [event.sender, getattr(event, "state_key", "")])
        return event_allowed(event, state_events, self._agent) and self._governance_allows(event, state_events), None

    async def check_event_for_spam(self, event: Any) -> Any:
        if not await self._live_event(event):
            return Codes.FORBIDDEN
        # Synapse runs this, not check_event_allowed, on events from other servers.
        if hasattr(event, "room_id") and event.room_id is not None:
            if not isinstance(event.room_id, str) or not event.room_id.startswith("!"):
                return Codes.FORBIDDEN
            state = await self._api.get_room_state(event.room_id)
            event, state = await self._trusted_partner_view(state, event.room_id, event)
            state, _ = await self._guest_state(state, event.room_id, [event.sender, getattr(event, "state_key", "")])
            if not event_allowed(event, state, self._agent) or not self._governance_allows(event, state):
                return Codes.FORBIDDEN
        elif event.type in ENCRYPTION:
            return Codes.FORBIDDEN
        if not event.is_state():
            return NOT_SPAM
        if event.sender == self._agent:
            return NOT_SPAM
        if event.type == OCCUPANCY:
            return NOT_SPAM if event.sender == self._room_access else Codes.FORBIDDEN
        content = event.content
        if (
            event.type in LOCKED_STATE
            or (event.type == "m.room.join_rules" and content.get("join_rule") != "invite")
            or (
                event.type == "m.room.history_visibility"
                and content.get("history_visibility") == "world_readable"
            )
        ):
            return Codes.FORBIDDEN
        return NOT_SPAM

    async def _trusted_partner_view(self, state, room, event=None):
        create = state.get(('m.room.create', ''))
        creator = getattr(create, 'sender', None)
        if self._authority is None or creator == self._agent or not _is_valid_user_id(creator):
            return event, state
        host = creator.partition(':')[2]
        decision = await self._authority.decide(self._agent, room, 'event')
        policy = state.get(('io.kodera.room.policy', ''))
        boundary = state.get(('m.room.server_acl', ''))
        content = getattr(policy, 'content', None)
        if not (decision['allowed'] is True and decision['role'] in {'local', 'partner'}
                and creation_mode(getattr(create, 'content', None)) == 'partner'
                and getattr(policy, 'sender', None) == creator
                and getattr(boundary, 'sender', None) == creator
                and isinstance(content, Mapping)
                and server_list(content.get('federation_servers')) == (self._server,)
                and self._servers_allowed((host,))
                and acl_matches(getattr(boundary, 'content', None), acl(self._server, (host,)))):
            return event, state
        # Core pins this exact shared room. From the receiving organisation's view,
        # its own server is local and the immutable creator's server is the partner.
        # The creator's local-member projection cannot enumerate the receiving realm.
        content = {key: value for key, value in content.items() if key != 'local_members'}
        content['federation_servers'] = [host]
        mirrored = dict(state)
        for kind in ('m.room.create', 'm.room.server_acl'):
            mirrored[(kind, '')] = EventView(state[(kind, '')], sender=self._agent)
        mirrored[('io.kodera.room.policy', '')] = EventView(policy, sender=self._agent, content=content)
        if event is not None and event.sender == creator:
            event = EventView(event, sender=self._agent)
        return event, mirrored

    async def _guest_state(self, state, room, users):
        _, state = await self._trusted_partner_view(state, room)
        from types import SimpleNamespace
        if self._authority is None:
            return state, set()
        policy = state.get(('io.kodera.room.policy', ''))
        if policy is None or not self._governance_valid(policy):
            return state, set()
        guests = set()
        for user in users:
            if not _is_valid_user_id(user) or user in self._trusted_services:
                continue
            decision = await self._authority.decide(user, room, 'join')
            if decision['allowed'] is True and decision['role'] == 'single_channel_guest':
                guests.add(user)
        if not guests:
            return state, guests
        content = dict(policy.content)
        for key in ('members', 'local_members'):
            if key in content:
                content[key] = sorted(set(content[key]) | guests)
        return {**state, ('io.kodera.room.policy', ''): SimpleNamespace(sender=policy.sender, content=content)}, guests

    async def _live_allows(self, user, room, action):
        if user in self._trusted_services:
            return True
        if self._authority is None:
            return True
        return (await self._authority.decide(user, room, action))['allowed'] is True

    async def _live_event(self, event):
        room = getattr(event, 'room_id', '') or ''
        if self._authority is not None and event.sender not in self._trusted_services:
            decision = await self._authority.decide(event.sender, room, 'event')
            if decision['allowed'] is not True:
                return False
            if decision['role'] == 'single_channel_guest' and event.is_state():
                if not (event.type == 'm.room.member' and getattr(event, 'state_key', '') == event.sender and event.content.get('membership') in {'join', 'leave'}):
                    return False
        if event.type == 'm.room.member' and event.content.get('membership') == 'invite':
            if not await self._live_allows(event.sender, room, 'invite'):
                return False
        if event.type == 'm.room.member' and event.content.get('membership') in {'join', 'invite', 'knock'}:
            return await self._live_allows(getattr(event, 'state_key', ''), room, 'join')
        return True

    async def request_allowed(self, user, path, method):
        if self._authority is None:
            return False
        decision = await self._authority.decide(user, '', 'directory')
        if decision['role'] == 'none':
            return False
        if decision['role'] != 'single_channel_guest':
            return decision['allowed'] is True
        request = guest_request(path, method)
        if request is None:
            return False
        room, action = request
        if action == 'session':
            return await self._live_allows(user, '', 'session')
        scoped = await self._authority.decide(user, room, action)
        return scoped['allowed'] is True and scoped['role'] == 'single_channel_guest'

    def _governance_valid(self, policy_event: Any) -> bool:
        content = getattr(policy_event, "content", {})
        if getattr(policy_event, "sender", None) != self._agent:
            return False
        if content.get("audience") not in ("all", "listed") or type(content.get("read_only")) is not bool:
            return False
        if type(content.get("archived", False)) is not bool:
            return False
        if type(content.get("local_only", False)) is not bool:
            return False
        if type(content.get("ai_enabled", False)) is not bool:
            return False
        for key in ("members", "exempt"):
            values = content.get(key)
            if not isinstance(values, (list, tuple)) or not all(_is_valid_user_id(value) for value in values):
                return False
        if "local_members" in content:
            local_members = content.get("local_members")
            if not isinstance(local_members, (list, tuple)) or not all(
                _is_valid_user_id(value) for value in local_members
            ):
                return False
        banned, muted = content.get('banned', ()), content.get('muted_until', {})
        if not isinstance(banned, (list, tuple)) or not all(_is_valid_user_id(value) for value in banned):
            return False
        if not isinstance(muted, Mapping) or not all(_is_valid_user_id(value) and isinstance(until, str) for value, until in muted.items()):
            return False
        return content["audience"] != "listed" or set(content["exempt"]) <= set(content["members"])

    def _partner_content(self, content: Any, *, allow_archived: bool = False) -> tuple[str, ...] | None:
        if not isinstance(content, Mapping):
            return None
        servers = server_list(content.get("federation_servers"))
        if not servers or self._server in servers or not self._servers_allowed(servers):
            return None
        if not (
            type(content.get("version")) is int and content["version"] == 1
            and content.get("kind") == "text"
            and content.get("allow_member_invites") is True
            and content.get("allow_federated_invites") is True
            and content.get("local_only") is False
            and content.get("audience") == "all"
            and content.get("read_only") is False
            and (content.get("archived", False) is False or (allow_archived and content.get("archived") is True))
        ):
            return None
        return servers

    def _servers_allowed(self, servers: tuple[str, ...]) -> bool:
        # Open removes only the operator-wide allowlist. Every room still pins its
        # bounded public servers, exact ACL and invite-only membership at creation.
        return self._federation_mode == "open" or (self._federation_mode == "partner" and set(servers) <= self._federation_servers)

    def _partner_federation_allowed(self, state: Any, user: str | None = None) -> bool:
        """A room cannot acquire federation by changing a mutable policy on a legacy room."""
        policy = state.get(("io.kodera.room.policy", ""))
        create = state.get(("m.room.create", ""))
        partners = self._partner_content(getattr(policy, "content", None))
        expected = acl(self._server, partners or ())
        return (
            getattr(policy, "sender", None) == self._agent
            and getattr(create, "sender", None) == self._agent
            and creation_mode(getattr(create, "content", None)) == "partner"
            and partners is not None and self._governance_valid(policy)
            and getattr(state.get(("m.room.server_acl", "")), "sender", None) == self._agent
            and acl_matches(getattr(state.get(("m.room.server_acl", "")), "content", None), expected)
            and (user is None or (_is_valid_user_id(user) and user.partition(":")[2] in partners))
        )

    def _federation_boundary_allows(self, event: Any, state: Any) -> bool:
        # This runs before the administrative account's governance exemption. A local
        # service may reconcile local users and remove remote users, never bypass a room's
        # remote admission boundary. Matrix's native event authorization still applies.
        create = (
            event
            if event.type == "m.room.create" and getattr(event, "state_key", None) == ""
            else state.get(("m.room.create", ""))
        )
        creation = getattr(create, "content", {}) if create is not None else None
        creator = getattr(create, "sender", None)
        if create is None or not _is_valid_user_id(creator) or not isinstance(creation, Mapping):
            return False
        membership = event.content.get("membership") if event.type == "m.room.member" else None
        target = getattr(event, "state_key", None)
        if event.sender != self._agent:
            own_leave = membership == "leave" and target == event.sender
            if (
                not own_leave
                and (not isinstance(creator, str) or not self._api.is_mine(creator))
                and not self._partner_federation_allowed(state)
            ):
                return False
        if event.type == "io.kodera.room.policy" and event.content.get("allow_federated_invites") is True:
            if creation_mode(creation) != "partner" or self._partner_content(event.content, allow_archived=True) is None:
                return False
        if creation_mode(creation) == "partner" and event.type == "m.room.join_rules" and event.content.get('join_rule') != "invite":
            return False
        if event.type == "m.room.server_acl":
            policy = state.get(("io.kodera.room.policy", ""))
            partners = self._partner_content(getattr(policy, "content", None)) if creation_mode(creation) == "partner" else ()
            # Synapse checks the initial ACL before the initial policy is visible. The creation
            # hook binds its exact approved servers immutably. This bootstrap admits no remote
            # membership: admission still requires the complete trusted policy and ACL state.
            if policy is None and creation_mode(creation) == "partner":
                partners = server_list(creation.get("io.kodera.room.initial_partner_servers"))
                if event.sender != self._agent or getattr(create, "sender", None) != self._agent or not partners or self._server in partners or not self._servers_allowed(partners):
                    return False
            if not acl_matches(event.content, acl(self._server, partners or ())):
                return False
        if membership in {"join", "invite", "knock"}:
            if not _is_valid_user_id(target) or not self._api.is_mine(target):
                if not self._partner_federation_allowed(state, target):
                    return False
        if not self._api.is_mine(event.sender):
            if membership == "leave" and target == event.sender:
                return True
            return self._partner_federation_allowed(state, event.sender)
        return True

    def _governance_allows(self, event: Any, state: Any) -> bool:
        if not self._federation_boundary_allows(event, state):
            return False
        if self._is_ai_user(event.sender):
            own_ai_leave = (
                event.type == "m.room.member"
                and getattr(event, "state_key", None) == event.sender
                and event.content.get("membership") == "leave"
            )
            if not own_ai_leave and not self._ai_room_allowed(state):
                return False
        if (
            event.type == "m.room.member"
            and event.content.get("membership") in {"join", "invite", "knock"}
            and self._is_ai_user(getattr(event, "state_key", None))
            and not self._ai_room_allowed(state)
        ):
            return False
        if event.sender == self._agent:
            return True
        policy_event = state.get(("io.kodera.room.policy", ""))
        content = getattr(policy_event, "content", None)
        if not _has_governance(content):
            return True
        if not self._governance_valid(policy_event):
            return False
        if event.sender in content.get('banned', ()):
            return event.type == 'm.room.member' and getattr(event, 'state_key', None) == event.sender and event.content.get('membership') == 'leave'
        if event.type == 'm.room.member' and event.content.get('membership') in {'join', 'invite', 'knock'} and getattr(event, 'state_key', None) in content.get('banned', ()):
            return False
        if _active_mute(content, event.sender):
            return (
                event.type == "m.room.member"
                and getattr(event, "state_key", None) == event.sender
                and event.content.get("membership") == "leave"
            )
        if content.get("archived") is True:
            own_leave = (
                event.type == "m.room.member" and getattr(event, "state_key", None) == event.sender
                and event.content.get("membership") == "leave"
            )
            return own_leave or (event.type == OCCUPANCY and event.sender == self._room_access)
        if event.type == "m.room.member":
            membership = event.content.get("membership")
            target = getattr(event, "state_key", None)
            if membership in {"join", "invite", "knock"} and content["audience"] == "listed":
                if target not in content["members"] and not (target == self._room_access and membership == "join" and content.get("kind") == "audio"):
                    return False
                if membership == "invite" and event.sender not in content["members"]:
                    return False
            if (
                membership in {"join", "invite", "knock"}
                and "local_members" in content
                and isinstance(target, str)
                and self._api.is_mine(target)
                and not (target == self._room_access and membership == "join" and content.get("kind") == "audio")
                and target not in content["local_members"]
            ):
                return False
            # A user's own join/leave is not an announcement state edit. Matrix's
            # native membership authorization still applies after this additional gate.
            if target == event.sender and membership in {"join", "leave"}:
                return True
        # Only the service's canonical audio occupancy state bypasses audience/posting gates.
        if event.type == OCCUPANCY:
            return (
                self._room_access is not None
                and event.sender == self._room_access
                and event.is_state()
                and getattr(event, "state_key", None) == ""
                and content.get("kind") == "audio"
            )
        if content["audience"] == "listed" and event.sender not in content["members"]:
            return False
        if self._room_access is not None and event.sender == self._room_access:
            return False
        if (
            "local_members" in content
            and self._api.is_mine(event.sender)
            and event.sender != self._room_access
            and event.sender not in content["local_members"]
        ):
            return False
        if content["read_only"] and (
            event.is_state() or event.type in {"m.room.message", "m.sticker", "m.room.encrypted"}
        ):
            if event.sender in content["exempt"]:
                return True
            levels = getattr(state.get(("m.room.power_levels", "")), "content", {})
            # Ignore users_default: making it permissive must not promote every member.
            users = levels.get("users", {}) if isinstance(levels, Mapping) else {}
            power = users.get(event.sender, 0) if isinstance(users, Mapping) else 0
            return (
                type(power) is int and power >= 50
                and _membership_of(state.get(("m.room.member", event.sender))) == "join"
            )
        return True


def _has_governance(content: Any) -> bool:
    return isinstance(content, Mapping) and any(
        key in content
        for key in (
            "read_only",
            "audience",
            "members",
            "exempt",
            "banned",
            "muted_until",
            "local_members",
        )
    )


def _make_scope_resource(policy):
    try:
        from synapse.http.server import DirectServeJsonResource
    except ImportError:
        return None

    class ScopeResource(DirectServeJsonResource):
        isLeaf = True

        async def _async_render_GET(self, request):
            path = request.getHeader('X-Original-URI')
            method = request.getHeader('X-Original-Method')
            if policy._authority is None or public_request(path, method) or method == 'OPTIONS':
                return 200, {'allowed': True}
            requester = await policy._api.get_user_by_req(request)
            if not await policy.request_allowed(requester.user.to_string(), path, method):
                raise SynapseError(403, 'Channel scope refused', errcode=Codes.FORBIDDEN)
            return 200, {'allowed': True}

    return ScopeResource()


def _make_dm_member_resource(policy: KoderaPolicy) -> Any | None:
    try:
        from synapse.http.server import DirectServeJsonResource, respond_with_json
    except ImportError:
        return None

    class _DmMemberResource(DirectServeJsonResource):
        isLeaf = True

        def __init__(self, owner: KoderaPolicy) -> None:
            super().__init__()
            self._policy = owner

        def _send_response(self, request: Any, code: int, response_object: Any) -> None:
            respond_with_json(
                request,
                code,
                response_object,
                send_cors=False,
                canonical_json=self.canonical_json,
            )

        async def _async_render_GET(self, request: Any) -> tuple[int, dict[str, bool]]:
            requester = await self._policy._api.get_user_by_req(request)
            args = getattr(request, "args", None) or {}
            raw_rooms = args.get(b"room_id")
            raw_users = args.get(b"user_id")
            if (
                not isinstance(raw_rooms, list)
                or len(raw_rooms) != 1
                or not isinstance(raw_users, list)
                or len(raw_users) != 1
            ):
                raise SynapseError(
                    400,
                    "room_id and user_id query parameters are required",
                    errcode=getattr(Codes, "MISSING_PARAM", Codes.FORBIDDEN),
                )
            try:
                room_id = (
                    raw_rooms[0].decode("utf-8")
                    if isinstance(raw_rooms[0], bytes)
                    else str(raw_rooms[0])
                )
                user_id = (
                    raw_users[0].decode("utf-8")
                    if isinstance(raw_users[0], bytes)
                    else str(raw_users[0])
                )
            except UnicodeDecodeError:
                raise SynapseError(
                    400,
                    "Query parameters must be valid UTF-8",
                    errcode=getattr(Codes, "INVALID_PARAM", Codes.FORBIDDEN),
                ) from None
            joined = await self._policy.dm_member_joined(
                requester.user.to_string(), room_id, user_id
            )
            return 200, {"joined": joined}

    return _DmMemberResource(policy)


def _asks_for_encryption(config: dict[str, Any]) -> bool:
    initial_state = config.get("initial_state")
    if not isinstance(initial_state, list):
        return False
    return any(isinstance(state, dict) and state.get("type") == "m.room.encryption" for state in initial_state)


_ROOM_ID_RE = re.compile(r"!([!-9;-~]{1,128}:[A-Za-z0-9.:-]{1,253}|[A-Za-z0-9_-]{43})\Z")


def _is_valid_room_id(room_id: Any) -> bool:
    return (
        isinstance(room_id, str)
        and 1 < len(room_id) <= 255
        and _ROOM_ID_RE.fullmatch(room_id) is not None
    )


def _is_valid_user_id(user_id: Any) -> bool:
    if not isinstance(user_id, str) or not user_id.startswith("@") or any(c.isspace() for c in user_id):
        return False
    localpart, sep, domain = user_id[1:].partition(":")
    return bool(sep and localpart and domain and not domain.startswith(":"))


def _membership_of(member_event: Any) -> str | None:
    if member_event is None:
        return None
    membership = getattr(member_event, "membership", None)
    if isinstance(membership, str):
        return membership
    content = getattr(member_event, "content", None)
    if isinstance(content, Mapping):
        value = content.get("membership")
        if isinstance(value, str):
            return value
    return None


def _active_mute(content: Mapping, user: str) -> bool:
    from datetime import UTC, datetime
    value = content.get('muted_until', {}).get(user)
    if value is None:
        return False
    try:
        until = datetime.fromisoformat(value.replace('Z', '+00:00'))
        return until.tzinfo is None or until > datetime.now(UTC)
    except (TypeError, ValueError, AttributeError):
        return True
