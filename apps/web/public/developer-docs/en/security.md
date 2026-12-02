# Architecture & security

> Understand what ships, what is bounded, and what remains an integration seam.

## Identity and room policy

An external Keycloak-style OIDC issuer can provide identity. WebAuthn/hwk assurance belongs to the configured identity policy, not to a badge or local UI assertion. Community brings no identity provider.

synapse-policy 0.1.8 enforces the configured room policy alongside the room-access service. Authenticated membership and grants come from the control plane; local previews grant none.

> Clients and SDK use Apache-2.0; server and Synapse policy use AGPL-3.0-or-later. Enterprise Edition has a separate commercial licence.

## Rust codecs, audio and proximity

kodera-rs supplies identifiers, bounded native metadata, ProximityFrame v1 signed message codecs and v2 rotating 27-byte discovery beacons, plus opt-in OpenMLS/Megolm/passkey crypto and wasm32 browser bindings. The public packet audits verify Ed25519 v1 signatures and HMAC-SHA256 v2 discovery tags; neither proves membership, distance or live radio availability, and v1 TTL is unsigned by design.

Web sound synthesis defines SYNTH_SAMPLE_RATE = 48000. This does not establish a shipping Rust DSP engine or a native audio hardware provider. Optional native/wasm32 crypto and hardware/provider seams must not be presented as active E2EE relay, OS-keyring or radio integrations.

> No active BLE radio, end-to-end media encryption or emergency-service guarantee is created by this reference.

## Portable theme metadata

kodera-theme:v1: is a bounded theme share format, capped at 2048 UTF-8 bytes in the native codec. Its canonical base64 encodes a strict five-RGB JSON schema, with four curated presets.

A theme code carries visual metadata. Base64 is not encryption; do not put secrets or permission claims in it. Native profile/IAM previews are not authenticated grants.

> Only example templates belong in version control. Never commit environment secrets, private keys or live tenant identifiers.

## Scoped agents and declarative community rules

AgentPrincipal kda_ bearer tokens are shown only on creation or rotation. The server stores their SHA-256 digest and rechecks the active human owner/admin sponsor, workspace cutoff, granted message/thread scopes, channel allowlist and current confidentiality on each dispatch. Rotation and revocation immediately retire the old token; per-minute counters are atomic. Room-wide mentions are neutralized and agent actions retain sponsor attribution.

Community Automation accepts only bounded onboarding, literal moderation, scheduled_digest and slash_command configurations. Rules cannot contain regex patterns, executable code or external webhooks, and cannot access confidential channels or assign privileged roles. The simulator evaluates member_joined, message_posted and slash_command events without writing data or delivering messages. Scheduled digest execution is separate from this configuration and simulation API.

Community self-hosting opens all 25 active rules. Hosted workspaces include three starter rules; additional rules require an active entitlement or subscription. Only workspace owners and administrators manage agents, rules and simulations.

## Sources

- [ARCHITECTURE.md](https://github.com/kodera-hq/kodera/blob/main/ARCHITECTURE.md)

- [packages/kodera-rs/README.md](https://github.com/kodera-hq/kodera/blob/main/packages/kodera-rs/README.md)

- [packages/kodera-rs/docs/native-crypto.md](https://github.com/kodera-hq/kodera/blob/main/packages/kodera-rs/docs/native-crypto.md)

- [packages/synapse-policy/README.md](https://github.com/kodera-hq/kodera/blob/main/packages/synapse-policy/README.md)

- [apps/web/src/features/sounds/synth.ts](https://github.com/kodera-hq/kodera/blob/main/apps/web/src/features/sounds/synth.ts)

- [apps/server/apps/extensions/agent_principals.py](https://github.com/kodera-hq/kodera/blob/main/apps/server/apps/extensions/agent_principals.py)

- [apps/server/apps/extensions/community_automation.py](https://github.com/kodera-hq/kodera/blob/main/apps/server/apps/extensions/community_automation.py)
