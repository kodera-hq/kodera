# ADR-0027: Matrix session exchange for native clients

**Status:** Proposed
**Owner:** API seat
**Deciders:** the API seat and the security seat, on the mobile V1 plan's decision DP-B1 (backend contract B1). Fleet confirms the deployment, key-handling and agent consequences before acceptance.

**Upon acceptance, partly supersedes [ADR-0018](0018-messaging-and-audio-rooms-in-the-pilot.md)** for two points only: its "Registration closed" bullet gains a second sign-in path that still derives from the organisation's realm (this record), and its revisit trigger "native apps need Matrix Authentication Service" is answered by this record instead. ADR-0018 stays in force for everything else.

## Context

A native client (iOS, Android, desktop) signs the member in to the workspace's realm with Authorization Code and PKCE (ADR-0006). It holds an access token that Core accepts, a refresh token (an offline grant in store builds) and an ID token. To read or write a single message it then needs a **second** credential: a Matrix access token on the workspace's homeserver. Today the only way to get one is a second interactive sign-in, Synapse's OIDC SSO, in a browser sheet:

- Synapse is a confidential OIDC client of the realm (`client_id: synapse`, `subject_template` and `localpart_template` both `{{ user.sub }}`, `allow_existing_users: false`). Password sign-in and registration are off ([`configure_synapse.py`](../../../../deploy/community/configure_synapse.py), `configure`).
- Synapse asks for an extra confirmation on any SSO redirect outside its `sso.client_whitelist`, which lists only the web callback `/espace/callback`.

This second sign-in is the root cause of the iOS P0 "no message shows in any room" (audit SI-03): the system sheet makes the scene inactive, the client stops loading, and that cancellation tears the authentication session down. Android never obtains a Matrix session: its browser layer refuses the Matrix client's `https://` callback. Even with both defects fixed, an interactive step cannot serve what the V1 needs at app start and in the background: workspace-wide sync (unreads, mentions, the Notifications tab, direct messages), push pushers (contract B2) registered with each homeserver's Matrix token, the iOS notification service extension reading an event in a separate process, and audio-room media tokens, which room-access mints only for the member's own Matrix token ([`room_access/README.md`](../../room_access/README.md)).

Facts this record relies on:

- **Realms and homeservers.** A homeserver admits exactly one realm; its `server_name` is `{slug}.{matrix domain}` (ADR-0023). One realm can serve several homeservers: an organisation's second tenant reuses its realm (ADR-0006) and has its own homeserver. Shared-realm organisations (`Organisation.shared_realm`) and the default community share one realm and one homeserver across organisations. Core records each tenant's `realm` (`Tenant` in the Core contract).
- **Clients learn the homeserver from Core.** The Core contract derives `server_name` from the tenant's `slug`, which `getTenant` and `listTenants` return to every member (`org_member` included).
- **ADR-0003:** the internet-facing API holds no infrastructure credential. A key that can open a Synapse session for any member is such a credential; it stays on the tenant VM.
- **The tenant agent** holds the homeserver's administrator token and the member set in force (ADR-0016). `released_subjects` is a subset of `active_subjects`: Core computes it as the subjects that were inactive and are active again (`released = was_inactive & active`, `apps/engine_intents/services.py`), and the agent reactivates their accounts. The agent manages exactly one Matrix account per subject, `@{subject lowercased}:{server_name}` (`Synapse.user_id`); it creates, deactivates, reactivates and erases that account only (`Synapse.converge`, `tenant_agent/synapse.py`). It creates the account, bound to the subject through `external_ids`, for an active member it joins to a channel. A join records no member set (ADR-0016): a newcomer is listed active only by the next set.
- **Core accepts only access tokens:** the payload `typ` must be `Bearer` and `aud` must contain `kodera-server` (`verify_access_token`, `services/identity/access_tokens.py`).
- **The realm's native clients are public clients** (`kodera-ios`, `kodera-android`, `kodera-desktop` in `worker/vendor/keycloak/org-realm-template.json`). Keycloak's standard token exchange accepts requests only from confidential clients ([Keycloak, "Configuring and using token exchange"](https://www.keycloak.org/securing-apps/token-exchange)), so a native app cannot obtain a token for a narrower audience without a second interactive grant. The realm's token lifespan is 300 s (`accessTokenLifespan`); a Keycloak ID token lives as long.
- **Synapse lifetimes:** `refreshable_access_token_lifetime: 5m`, `refresh_token_lifetime: 24h`, and `rc_login.account` a burst of 5 refilled at 0.003 per second (`configure_synapse.py`, `RATE_LIMITS`).

## Decision

A native client exchanges a **fresh realm ID token** for a Matrix session on one homeserver, **without any browser step**, at a new service on that homeserver's tenant VM. The service asks the tenant agent whether the subject is an active member with an existing bound account, signs a short-lived login assertion with a key that never leaves the VM, and logs the member in through Synapse's stock JSON Web Token login (`jwt_config`, login type `org.matrix.login.jwt`). The member's realm sign-in is the only interactive step.

### Scope of v1

V1 is deliberately small. It is offered only where **all** of the following hold; everywhere else the client keeps the interactive SSO path, and sends no credential to any exchange.

1. **The issuer is a Kodera-operated Keycloak realm.** A third-party or self-hosted identity provider (the Community stack's `KODERA_AUTH_TRUST`) is out of scope.
2. **The realm is dedicated, and this is the only homeserver of that realm with the exchange on.** Shared-realm organisations and the default community are out of scope.
3. **The member already has the account the agent manages, bound to their subject.** The exchange never creates an account.
4. **Core advertises the exchange for that tenant.** Nothing else enables it.

Everything this record does not decide is listed under "Out of scope for v1".

### The credential: the realm ID token, never an access token

The client sends the ID token its realm returned on its latest code exchange or refresh, obtained for this one request. It never sends an access token.

- **It is not valid at Core.** Its payload `typ` is `ID` and its `aud` is the native client, so Core's verifier refuses it on two counts. A negative test fixes this.
- **It needs no realm change and no new grant.** Keycloak returns an ID token on every refresh while the grant's scope holds `openid`, which every native grant does. An app upgraded over an existing grant exchanges at once.
- **The service checks it as a Keycloak ID token**, separating the two `typ` values that Keycloak sets:
  - *JOSE header:* `alg` is `RS256` or `ES256`; `kid` names exactly one key of the pinned issuer's JWKS, discovered from that issuer's metadata, never from the token; `typ`, when present, is `JWT`; `jku`, `x5u`, `jwk`, `x5c`, `crit` and `b64` are refused.
  - *Payload:* `iss` is the pinned issuer, compared before any signature work; `typ` is exactly `ID`, so Keycloak's access (`Bearer`), refresh (`Refresh`) and logout (`Logout`) tokens are refused, and a token with no payload `typ` is refused; an `events` claim is refused; `aud` is exactly one of `kodera-ios`, `kodera-android`, `kodera-desktop` (a string, or an array of that one value), and `azp` is present and equal to it; `sub`, `iat`, `exp` and `jti` are present with strict types; `exp` is in the future, `iat` is at most 300 s old and not in the future (30 s leeway), and `exp − iat` is at most 600 s.

### Where the client sends it: only where Core says

- **Core advertises the URL.** The `Tenant` resource gains a read-only `matrix_session_exchange_url`, `null` unless the exchange is on for that tenant and the tenant meets the scope above. Its value is `https://{the tenant's Matrix client-API host}/_kodera/matrix/session`, written by Core from the host recorded when the tenant was provisioned, never from `.well-known` or from `server_name` alone.
- **The client uses that URL and nothing else.** It reads it from its authenticated `getTenant` or `listTenants` answer and also checks it: `https`, the default port, no user information, query or fragment, on `server_name` or a host under it. **When the field is `null` or absent, or fails that check, the client sends no credential anywhere** and uses the interactive path where it works ("Availability and fallback").
- **The request follows no redirect and uses no proxy.** An advertised endpoint that answers outside this contract (a `3xx`, a `404` or `405`, or a `502`, `503` or `504` that persists after back-off) is treated as unavailable. The credential then reached only the tenant's own edge, where it is valid nowhere else.

### One exchange-enabled homeserver per realm

An ID token's audience is the native client, not a tenant, and Keycloak cannot narrow it for a public client (Context). Any homeserver that admits the realm and runs the exchange would therefore accept the same token. V1 makes that set one homeserver:

- **Core enforces it when the flag is set.** The exchange is a per-tenant desired-state flag, set by a staff operation, never by a customer. Core refuses it for a tenant whose organisation is `shared_realm` or the default community, and for a second non-deleted tenant on the same realm; a database constraint (unique `realm` among tenants with the flag on) holds the rule under concurrency.
- **The VM enforces the rest.** The service admits exactly one issuer, its own realm. A sibling tenant of the same realm cannot turn the flag on, so it runs no service and has no route.

Binding the credential to one tenant, so that a realm with several homeservers can use the exchange, is a follow-up decision.

### The service

- **`matrix-session`**, one process per tenant VM, a sibling of room-access. It ships in Core's image and imports nothing from Django or `apps/`. The tenant's edge publishes it on the **homeserver's client-API origin**, the one that serves `/_matrix/*` and `/_kodera/rooms/token`, at `POST /_kodera/matrix/session` and `POST /_kodera/matrix/session/sign-out`, only while the flag is on. Its listener binds to the VM's internal network.
- **Its credential:** the private half of one ES256 signing key, generated on the VM, readable only by this process, never sent to Core and never backed up; a restore generates a new key. It holds no Synapse administrator token, no Matrix account, no Core credential and no LiveKit key.
- **Its one dependency on the VM:** the tenant agent's local socket.

### The tenant agent's local socket

The agent gains a Unix socket on a volume shared only with `matrix-session`. It checks the peer's user ID (`SO_PEERCRED`) and serves two operations. Nothing else on the VM can call them, and the edge cannot reach them. Each runs atomically against the agent's durable local state.

| Operation | What the agent does | Answer |
|---|---|---|
| `admit(sub, jti, exp, iat, device_id)` | Consumes `jti` (refused if already seen; kept until `exp` plus 60 s). Refuses when `iat` is not later than the sign-out watermark of `device_id` plus 30 s. Then resolves the account (next section). | `ready` with the user ID; or `not-ready`, `ended`, `replayed`, `signed-out` |
| `sign_out(sub, jti, exp, device_ids)` | Consumes `jti` as above. Writes a watermark, the current time, for each device ID (kept 15 minutes, longer than any admissible ID token). Then deletes each device of the subject's bound account through the administrator API; a missing device or account is success. | `done`, or `unavailable` if Synapse did not answer (the watermarks stay) |

### Eligibility and the account: current membership, the agent's one account

`admit` answers `ready` only for the account the agent's own lifecycle manages, so that deactivation and erasure always reach the account the exchange opened.

1. **Eligibility is the member set in force.** The subject must be in `active_subjects`. `released_subjects` is never consulted: every released subject is also active, so a reinstated member is eligible. A subject in `inactive_subjects`, or whose account is in the erasure ledger, is `ended`. A subject in no list, or any subject while no member set is stored, is `not-ready`.
2. **The account is `Synapse.user_id(sub)`,** the one the agent creates, deactivates, reactivates and erases. A subject with no such user ID is `not-ready`.
3. **It must already exist and be bound to the subject.** The agent looks up `GET /_synapse/admin/v1/auth_providers/{provider}/users/{sub}` under the homeserver's one SSO provider. If it returns exactly that user ID, the account is the member's. If it returns nothing, the account does not exist yet: `not-ready`. If it returns another user ID, the outcome is `not-ready` and the mismatch is logged for an operator: v1 never opens an account the lifecycle does not manage.
4. **The account must be active.** A deactivated account of an active member is about to be reactivated: `not-ready`.

The service signs the assertion for the localpart of the user ID `admit` returned, never one it derives. The exchange creates no account, sets no display name and writes nothing to Synapse except the login itself. A member without an account gets one the existing ways: the agent creates it when it joins them to a channel, or their first interactive sign-in does.

### What the service does, in order

1. **Shape and rate.** A bounded body (`application/json`, at most 2 KiB) and a bounded `Authorization: Bearer` value (at most 8 KiB, printable ASCII). The per-address limit applies before any verification work.
2. **The ID token,** checked as above.
3. **The per-device lock.** The service derives the `device_id` and holds an in-process lock on it until it answers; the sign-out takes the locks of both devices it ends, in a fixed order. The exchange and the sign-out of one device never interleave.
4. **`admit`** at the agent.
5. **The login.** The per-subject limit is charged here, only now that a login will be attempted. The service signs the assertion and calls Synapse, with a 20 s timeout.

The sign-out runs steps 1 to 3, then `sign_out` for the installation's `app` and `notifications` devices, and answers `204`.

The agent's outcomes map to answers: `ready` to the login; `not-ready` and `signed-out` to `409 account-not-ready`, the latter with `Retry-After` set to the rest of its 30 s margin, so that a member signing straight back in waits at most that long; `ended` to `403 access-ended`; `replayed` to `401`.

### How it signs in

- **The assertion:** ES256, `iss` = `kodera-matrix-session`, `aud` = `synapse:{server_name}`, `sub` = the resolved localpart, `iat`, `nbf`, `exp` = `iat` + 30 s, and a random `jti`. The pinned Synapse validates with 120 s of leeway and does not consume `jti`, so an assertion is accepted for up to about **150 s**. The test plan pins both edges of that window.
- **The call:** `POST /_matrix/client/v3/login` on the VM's internal network (`http://synapse:8008`), with `type: org.matrix.login.jwt`, the assertion, `refresh_token: true`, the derived `device_id` and the requested device display name. **The assertion never leaves the VM** and is never returned.
- **The client's address:** the service forwards the address the edge gave it in `X-Forwarded-For`, on the listener that trusts it (`x_forwarded` on port 8008), so Synapse's per-address limit counts members separately.
- **The answer:** Synapse's answer reduced to the contract's fields, with `Cache-Control: no-store`. A Synapse `429` is passed on, its `retry_after_ms` rounded up to seconds as `Retry-After`.
- **Synapse's configuration:** the tenant profile's generator writes `jwt_config: {enabled: true, algorithm: ES256, secret: <the public key, PEM>, subject_claim: sub, issuer: kodera-matrix-session, audiences: ["synapse:{server_name}"]}` only while the flag is on. It refuses another algorithm, a symmetric secret, a private key in `secret`, a missing `issuer` or `audiences`, and an issuer outside the Kodera-operated Keycloak.
- **An unknown outcome.** If the login times out, the service answers `503` and delivers nothing. Should Synapse complete the login later, the device holds tokens that nobody has received; it is inert, and it ends with the account's deactivation or the installation's next sign-out.

### `device_id`

- **The inputs:** the client sends an `installation_id` (16 to 32 random bytes, base64url, made once per installation and per issuer, kept in that issuer's vault entry) and a `role`: `app`, or `notifications` for the iOS notification service extension.
- **The derivation:** `device_id = "KDR" + base32(SHA-256("kodera-matrix-device/v1" ‖ server_name ‖ issuer ‖ sub ‖ installation_id ‖ role))[:26]`, each field length-prefixed. A client cannot name another member's device or one of its own web devices. The same installation lands on the same device on each homeserver, so a re-exchange neither multiplies devices nor changes room-access's LiveKit identity `{user_id}|{device_id}`.
- **The display name:** `initial_device_display_name`, 1 to 64 printable characters of generic product wording chosen by the app ("Kodera iOS"), never the person's name.

### Refresh, re-exchange and processes

- **Lifetimes are Synapse's, unchanged:** an access token lives 5 minutes; a refresh token lapses after 24 hours unused and is rotated on use. The exchange issues nothing longer-lived than the interactive path does.
- **Each refresh chain has one owner process.** A refresh token is single-use, and a lock held across iOS processes is unsafe (the system terminates a suspended process that holds one). The iOS **app** owns the `app` session, the realm grant and the pushers. The **extension** owns a separate `notifications` session: the app exchanges it on the extension's behalf, with its own fresh ID token, and writes it to the shared keychain access group; from then on only the extension refreshes it, and it holds no realm credential. If it finds its session lapsed, it shows B2's generic notice and marks the session for the app to re-exchange. Android handles pushes in the app's process and the desktop host has one process; each serialises its refreshes in process.
- **Matrix `401` with `soft_logout`:** the owner calls `POST /_matrix/client/v3/refresh`.
- **A refused Matrix refresh:** the app refreshes its realm grant for a fresh ID token and re-exchanges silently. **Every re-exchange re-checks current membership at the agent.** A `401` from the exchange never counts toward Core's rule that ends the realm session after repeated `401`s.
- **The realm grant refused:** the member signs in again, once, to the realm.

### Revocation in v1

V1 adds no revocation channel. It relies on two mechanisms, both ordered by the agent.

| Event | What ends the Matrix sessions |
|---|---|
| **Membership ends:** removal, suspension, departure, account deletion | The next member set holds the subject inactive. The agent deactivates `user_id(sub)`, which ends every token and device of that account at once; erasure also erases it (ADR-0018). Because v1 opens only that account, this reaches every exchanged session. From then on the exchange answers `403 access-ended`. |
| **Workspace sign-out on the device** | The client calls `/_kodera/matrix/session/sign-out` with a fresh ID token and its `installation_id`. The agent writes the watermarks, then deletes the installation's `app` and `notifications` devices, which removes their tokens and pushers. An exchange already holding the device lock finishes first and its device is then deleted; one that arrives later carries an ID token issued before the watermark and is refused (`409`, nothing issued). Only this device on this homeserver ends: another device of the member, and the member's other workspaces, stay signed in. The client calls it only when no other signed-in workspace on the same device uses this homeserver. |
| **Sign-out without a realm grant** | If the realm grant is already gone, the client cannot obtain an ID token. It then calls `POST /_matrix/client/v3/logout` with each device's own access token, refreshing first if it has expired; on iOS the app first claims the extension's keychain entry, so the extension cannot rotate the chain in between. |
| **Realm-level events:** a logout elsewhere, a lost phone, "sign out everywhere" | **Out of scope for v1.** As with today's interactive path, an exchanged session ends with its refresh token (24 h unused), the membership, or a sign-out on the device. No new exchange succeeds once the realm session yields no fresh ID token. |

### Rate limits

- **Per client address, before verification:** 30 requests per rolling minute.
- **Per subject, after verification, before `admit`:** 30 per rolling minute.
- **Per subject, charged only when a login is attempted:** a burst of 4, then one every 10 minutes. Synapse's per-account bucket is a burst of 5 refilled at 0.003 per second, so the exchange never takes more than 4 of its 5 slots, nor more than about 56 % of its refill. A `not-ready` answer costs nothing here. A first iOS launch uses 2: `app` and `notifications`.
- **Beyond any limit:** `429` with `Retry-After`. The limits cannot be turned off.

### Logging

- **Never logged:** the `Authorization` header, any ID, access or refresh token, the login assertion, the `installation_id`, a request or response body, or an upstream error's raw text.
- **Logged:** the `X-Request-Id`, the outcome type, the `device_id`, the issuer's host, and the first 12 hex characters of `SHA-256(jti)`. The Matrix user ID appears only on refusals, at warning level. An account binding mismatch is logged for an operator with the user IDs only.
- **Upstream failures** are logged by type and status, with no `exc_info` that could embed a header.

### Availability and fallback

- **The flag** is Core's per-tenant desired state, converged by Fleet onto the VM: when it is off, the service is not started, Synapse has no `jwt_config`, the edge has no route and Core advertises no URL. Turning it off takes effect at Core immediately; a client that still calls the URL meets an unavailable endpoint and falls back.
- **The client tries the exchange only when Core advertises it.** It falls back when there is no URL, when the endpoint is unavailable as defined above, and on `409 account-not-ready`. It never falls back on `401`, `403` or `429`, which an interactive sign-in would not cure.
- **The fallback is interactive SSO, and only where it works.** It is offered only behind a visible "Open messages" action, never at app start or in the background, and only on a platform where all of the following have merged: B13, the native callbacks in `sso.client_whitelist` (branch `fix/community-native-sso-whitelist-and-turn`); on iOS, the scene-lifecycle fix that stops the sign-in sheet from cancelling the first load (branch `fix/ios-matrix-sso-scene-inactive`); on Android, the Matrix callback fix (branch `fix/android-matrix-callback-and-back`). A platform without its fix shows "Messages are not available yet" with Retry, never a broken sheet.

## Out of scope for v1 — follow-up ADR

Each item keeps the interactive path, or the behaviour of today, until a follow-up record decides it.

- **Third-party and self-hosted identity providers,** including the Community stack. Their token profiles (no payload `typ`, optional `jti`, longer ID tokens, logout tokens signed with the same keys) need their own checks.
- **Realms with several exchange-enabled homeservers,** shared-realm organisations and the default community. They need the credential bound to one tenant.
- **Account creation by the exchange.** It needs create-only semantics in Synapse's admin API and one durable binding across the account's lifecycle.
- **Realm-initiated revocation:** back-channel logout fan-out from Core, "sign out everywhere", administrator-initiated device revocation, and offline-grant revocation.
- **An absolute session cap** (Synapse's `session_lifetime`, which would also bound the agent's and room-access's sessions).
- **Sender-constrained tokens (DPoP)** to close the stolen-token window.
- **The web console,** which would need `console` admitted and an exact-origin CORS rule like room-access's.

## API contract

The service is not part of the Core contract, as room-access is not. Once implemented, this fragment becomes its own contract file under `packages/api-contract/`. Its errors are RFC 9457 problem documents (`application/problem+json`) with `request_id` and `X-Request-Id`. Its new `type` values (`account-not-ready`, `access-ended`, `exchange-unavailable`) are added to `docs/api/CONVENTIONS.md` §6 when the contract file lands.

**Core contract change:** `Tenant` gains `matrix_session_exchange_url: {type: [string, 'null'], format: uri, readOnly: true}`, described as above.

```yaml
openapi: 3.1.0
info:
  title: Kodera Matrix session exchange
  version: 1.0.0
  description: >-
    Served on a tenant homeserver's client-API origin. Exchanges a fresh realm ID token of a native
    client for a Matrix session on that homeserver, or signs one installation's devices out.
    Native clients only; the URL comes only from Core's Tenant.matrix_session_exchange_url;
    no CORS; no redirect is ever followed.
servers:
  - url: '{exchange_url}'
    variables:
      exchange_url: {default: 'https://example.kodera.io/_kodera/matrix/session'}
paths:
  /:
    post:
      operationId: exchangeMatrixSession
      security: [{realmIdToken: []}]
      parameters:
        - {$ref: '#/components/parameters/XRequestIdIn'}
      requestBody:
        required: true
        content:
          application/json:
            schema:
              type: object
              additionalProperties: false
              required: [installation_id, role]
              properties:
                installation_id: {$ref: '#/components/schemas/InstallationId'}
                role: {enum: [app, notifications]}
                initial_device_display_name: {type: string, minLength: 1, maxLength: 64}
      responses:
        '200':
          description: The Matrix session. The client checks that user_id ends in ':{server_name}'.
          headers:
            Cache-Control: {schema: {const: no-store}}
            X-Request-Id: {$ref: '#/components/headers/XRequestId'}
          content:
            application/json:
              schema:
                type: object
                additionalProperties: false
                required: [user_id, device_id, access_token, refresh_token, expires_in_ms]
                properties:
                  user_id: {type: string}
                  device_id: {type: string, pattern: '^KDR[A-Z2-7]{26}$'}
                  access_token: {type: string}
                  refresh_token: {type: string}
                  expires_in_ms: {type: integer, minimum: 1}
        '400': {$ref: '#/components/responses/Problem'}   # malformed-request
        '401': {$ref: '#/components/responses/Problem'}   # unauthenticated: one answer for every token reason and a replayed jti
        '403': {$ref: '#/components/responses/Problem'}   # access-ended: terminal for this homeserver
        '409': {$ref: '#/components/responses/Retryable'} # account-not-ready (also an ID token issued before this device's sign-out): interactive fallback where available
        '413': {$ref: '#/components/responses/Problem'}   # payload-too-large
        '415': {$ref: '#/components/responses/Problem'}   # unsupported-media-type
        '429': {$ref: '#/components/responses/Retryable'} # rate-limited, or Synapse's own limit
        '431': {$ref: '#/components/responses/Problem'}   # Authorization header over 8 KiB
        '503': {$ref: '#/components/responses/Retryable'} # exchange-unavailable: agent, Synapse or issuer keys unreachable, or an unknown login outcome
  /sign-out:
    post:
      operationId: signOutMatrixDevices
      security: [{realmIdToken: []}]
      parameters:
        - {$ref: '#/components/parameters/XRequestIdIn'}
      requestBody:
        required: true
        content:
          application/json:
            schema:
              type: object
              additionalProperties: false
              required: [installation_id]
              properties:
                installation_id: {$ref: '#/components/schemas/InstallationId'}
      responses:
        '204':
          description: The installation's app and notifications devices on this homeserver are gone, or never existed.
          headers:
            X-Request-Id: {$ref: '#/components/headers/XRequestId'}
        '400': {$ref: '#/components/responses/Problem'}
        '401': {$ref: '#/components/responses/Problem'}
        '413': {$ref: '#/components/responses/Problem'}
        '415': {$ref: '#/components/responses/Problem'}
        '429': {$ref: '#/components/responses/Retryable'}
        '431': {$ref: '#/components/responses/Problem'}
        '503': {$ref: '#/components/responses/Retryable'} # the watermarks hold; retry with a fresh ID token
components:
  securitySchemes:
    realmIdToken:
      type: http
      scheme: bearer
      bearerFormat: JWT
      description: >-
        A Kodera-operated Keycloak realm ID token: pinned iss; payload typ exactly ID; JOSE typ JWT or
        absent; aud exactly one native client id and azp equal to it; iat at most 300 s old;
        single-use jti. Access, refresh and logout tokens are always refused.
  parameters:
    XRequestIdIn:
      {in: header, name: X-Request-Id, required: false, schema: {type: string, pattern: '^[A-Za-z0-9_-]{8,62}$'}}
  headers:
    XRequestId:
      required: true
      schema: {type: string, maxLength: 64}
  schemas:
    InstallationId:
      type: string
      pattern: '^[A-Za-z0-9_-]{22,43}$'
      description: 16 to 32 random bytes, base64url without padding, per installation and issuer.
    Problem:
      type: object
      required: [type, title, status, request_id]
      properties:
        type:
          enum:
            - https://kodera.io/problems/malformed-request
            - https://kodera.io/problems/unauthenticated
            - https://kodera.io/problems/access-ended
            - https://kodera.io/problems/account-not-ready
            - https://kodera.io/problems/payload-too-large
            - https://kodera.io/problems/unsupported-media-type
            - https://kodera.io/problems/rate-limited
            - https://kodera.io/problems/exchange-unavailable
        title: {type: string, maxLength: 200}
        status: {type: integer, minimum: 100, maximum: 599}
        detail: {type: string, maxLength: 2000}
        request_id: {type: string, maxLength: 64}
        retry_after_s: {type: integer, minimum: 1}
  responses:
    Problem:
      description: One answer per type, never the reason behind it.
      headers:
        X-Request-Id: {$ref: '#/components/headers/XRequestId'}
      content:
        application/problem+json:
          schema: {$ref: '#/components/schemas/Problem'}
    Retryable:
      description: Retry after Retry-After seconds, with a fresh ID token.
      headers:
        X-Request-Id: {$ref: '#/components/headers/XRequestId'}
        Retry-After: {required: true, schema: {type: integer, minimum: 1}}
      content:
        application/problem+json:
          schema: {$ref: '#/components/schemas/Problem'}
```

**What each answer means to the client, and to the member:**

| Answer | Client state | What the member sees |
|---|---|---|
| `200` | session stored in the issuer's vault entry, under this homeserver | the workspace, synced |
| `409` `account-not-ready` | nothing wiped; one retry after `Retry-After`, then the fallback; the exchange is tried again at the next app start | "Open messages" where the fallback works, otherwise "Messages are not available yet" with Retry |
| `403` `access-ended` | wipe this homeserver's Matrix sessions and pushers only | "You no longer have access to this workspace" |
| `401` | one retry with a fresh ID token; then the realm grant is refreshed, or the member signs in to the realm again | the ordinary realm sign-in, only if the realm grant is gone |
| `429` | wait `Retry-After` | nothing, unless the wait is long: "Try again in a moment" |
| unavailable (see above) | the fallback rule | as for `409` |

## Options considered

| Option | Why not chosen |
|---|---|
| **Exchange service on the tenant VM, Synapse `jwt_config`, the realm ID token, the agent deciding eligibility** (chosen) | Synapse runs unmodified with an upstream-maintained login type. The signing key stays on the VM (ADR-0003). The credential that reaches the VM is useless at Core. Eligibility and the account come from the agent, which already manages them. Costs: one small process per tenant and a two-operation local socket on the agent. |
| The realm **access token**, with a Matrix audience added by an optional client scope | It would still carry `kodera-server` (the native audience mapper is unconditional), so every tenant VM would receive tokens valid at Core. An existing grant cannot widen its scope at refresh. |
| **Keycloak standard token exchange (RFC 8693)** to a per-tenant audience | Keycloak admits it only from confidential clients; the native clients are public. |
| A second, Matrix-only OIDC client per platform | A second authorization grant is a second interactive sheet: the defect itself. |
| **Next-generation Matrix authentication (MSC3861) with Matrix Authentication Service** | It rebuilds every homeserver's authentication, adds a stateful service and a database per tenant, and migrates sessions; it removes the second step only if the service learns to trust realm tokens. **Revisit** if the fleet adopts it for other reasons. |
| **Keep interactive SSO** (with B13 and the two client fixes) | A sheet per homeserver and per lapsed refresh token, nothing in the background, no workspace-wide sync. It stays as the fallback, under the conditions above. |
| A custom login type in Kodera's Synapse policy module | OIDC verification inside the homeserver process and the AGPL module, for no gain over the agent's check. |
| A shared-secret (`HS256`) `jwt_config` | Synapse would hold a secret that can forge logins; with ES256 it holds only a public key. |
| Core mints the Matrix session, or a ticket the VM trusts | Core would hold a key that opens every tenant's homeserver, which ADR-0003 forbids. |

## Security analysis

| Threat | Control | Residual |
|---|---|---|
| The credential is replayed at Core | ID tokens only: payload `typ` `ID`, `aud` a native client. Core refuses both. A negative test at each end. | — |
| The credential is sent to a foreign host | The URL comes only from Core's authenticated `Tenant` answer, is checked against `server_name`, and is never followed through a redirect or proxy. No URL, no credential. | A compromised DNS zone of the tenant's domain, as for Matrix today. |
| The credential is replayed at a sibling homeserver | One exchange-enabled homeserver per realm, enforced by Core and a database constraint; no shared realm. | Lifted only by the follow-up binding decision. |
| A logout, refresh or access token presented as an ID token | Payload `typ` exactly `ID`; `events` refused; Keycloak sets a distinct payload `typ` on each. | Third-party issuers are out of scope. |
| A token of another realm, the staff realm or a non-native client | One pinned Kodera-operated issuer per homeserver; `aud` and `azp` allowlist. The assertion's `aud` is `synapse:{server_name}` and each VM has its own key. | — |
| The wrong account is opened | Only `user_id(sub)`, and only when the provider binding returns exactly it. The exchange never lets Synapse register or choose. | — |
| A removed member, or one whose sessions outlive removal | Eligibility is `active_subjects`. Removal deactivates `user_id(sub)`, the only account the exchange opens. | The agent's poll interval, as for every engine (ADR-0016). |
| A stolen ID token | Single-use `jti` at the agent, durable; `iat` at most 300 s old; rate limits. | A thief who uses it first, within 300 s, gets one session. DPoP is a follow-up. |
| A sign-out racing an exchange | The per-device lock in the service, and the agent's watermark against ID tokens issued before the sign-out. | An unknown login outcome can leave an inert device whose tokens nobody received. |
| Replay of the login assertion | 30 s plus 120 s leeway, internal network only, never returned or logged. | A process already on the VM, which can read Synapse's secrets anyway. |
| Signing-key disclosure | Readable only by the service; never backed up; Synapse holds the public half. Rotation rewrites `jwt_config` and restarts Synapse, then the service; no overlap needed. | Logins on that one homeserver, as the agent's administrator token already allows. |
| A chosen `device_id` | Derived by the service from `(server_name, issuer, sub, installation, role)`. | — |
| Login floods and lock-outs | Per-address and per-subject limits inside Synapse's account bucket; the client address forwarded; Synapse's `429` passed on. | — |
| Secrets in logs | The logging rule; a test captures every log line and asserts that no token, assertion or `installation_id` appears. | — |
| Use from a browser | No CORS header; `no-store`. | — |
| The local socket used by another process | A dedicated volume; the peer's user ID checked; two operations; unreachable from the edge. | — |

**Multiple realms per workspace.** A homeserver admits exactly one issuer; a configuration with zero or several stops the process. The staff realm is never admitted. Partner members (ADR-0025) and single-channel guests from another realm keep the interactive path.

## Consequences

### Native clients

- **Vault: one entry per issuer, Matrix sessions keyed inside it** by `(server_name, user_id)`: the `app` session and its pusher IDs, and on iOS the `notifications` session in the extension's keychain access group. Each session is sealed with additional authenticated data binding the issuer, the server name and the user ID. The current `KDV1` codec binds `(organisationId, deviceId)` and refuses a non-UUID, so this needs a new codec version, migrated once on first open. Switching workspace no longer wipes the vault.
- **The authentication layer returns the ID token.** Today `AppAuthBackend` on iOS and on Android discards the ID token of a fresh-token action. It must return the ID token of a forced refresh, one per exchange or sign-out; the desktop host's OIDC client likewise.
- **At app start,** after restoring each realm grant, the client exchanges or refreshes for the active workspace's homeserver first and for the others lazily, giving workspace-wide sync before any room opens.
- **iOS:** the exchange replaces `MatrixSsoAuthorizerBackend` where Core advertises it, which removes the sheet behind SI-03. **Android:** it replaces the Matrix SSO path and its refused callback. **Desktop:** the Rust host performs the exchange over IPC and keeps the sessions in its keychain backend. **Web:** unchanged.

### Server and other contracts

- **Core:** the `Tenant` field, the per-tenant flag with its eligibility checks and constraint, and **a member set recorded on join**, through the existing emitter. Without it a newcomer stays `not-ready` until an unrelated change; with it, the agent lists them active within one poll. This is a prerequisite for turning the flag on.
- **The tenant agent:** the local socket, its two operations, the `jti` ledger and the watermarks. These are Agent API changes.
- **Room-access and LiveKit:** no change. Room-access calls `whoami` with the member's Matrix token, and the stable `device_id` keeps the LiveKit identity stable.
- **Push (B2):** the `app` session registers the pusher on each homeserver. The client re-sets it, idempotently, after every re-exchange; sign-out and deactivation remove it with the device. The `notifications` device has no pusher.
- **Deployment:** the service in the tenant profile of Kodera-operated homeservers; the edge route on the Matrix client-API origin, present only with the flag; `jwt_config` behind the flag, with its mutation tests; a key-pair step in provisioning and rotation. No realm change. The Community stack is unchanged.
- **Easier:** everything on the mobile V1 critical path that needs a Matrix token at start. **Harder:** one more process per tenant, and an agent that answers a local socket.

## Rollout

1. **This record accepted** by the API and security seats, with Fleet's confirmation.
2. **Core** (the `Tenant` field, the flag and its constraint, the member set on join), **the agent socket, the service, the generator and the edge** land with the flag off, with the tests below green in CI.
3. **Lab:** the flag on; native debug builds exchange against it.
4. **Staging cell first:** one dedicated-realm staging tenant on `staging.kodera.io` with the flag on. Observed there: success rate, p95 latency, counts of `409`, `429` and `503`, every revocation row exercised by hand including a sign-out during an exchange, and a build upgraded over an existing grant exchanging without a new sign-in.
5. **Production,** tenant by tenant, eligible tenants only. Turning a tenant's flag off removes the URL from Core at once.
6. **Native SSO code** stays until the follow-up record covers the out-of-scope cases.

## Test plan

Each test must be able to fail; each refusal has a mutation that proves it.

- **Service, with fakes for Synapse, the issuer and the agent:**
  - every `401` reason gives the same answer: wrong `iss`, `aud` or `azp`; a missing `azp`; payload `typ` `Bearer`, `Refresh`, `Logout` or absent; a JOSE `typ` other than `JWT`; an `events` claim; expired; `iat` too old or in the future; `exp − iat` too long; `alg: none`; `HS256` with the public key; an unknown `kid`; a forbidden header; a replayed `jti`;
  - a real Keycloak logout token and a real refresh token, each refused;
  - `409` (including an ID token issued before the device's sign-out, with its `Retry-After`) and `403` mapped from the agent's outcomes, with `request_id` and `X-Request-Id`;
  - the per-subject login bucket untouched by `not-ready`;
  - an exchange and a sign-out of the same device serialised by the lock, in both orders;
  - a login timeout answers `503` and returns no token;
  - the `device_id` derivation stable, separating `role`, `server_name` and issuer; a malformed `installation_id` refused;
  - the rate limits, the body, header and content-type bounds, no CORS header, and the log-leak capture.
- **Agent:**
  - an active subject with its bound `user_id(sub)` → `ready`;
  - a released and active subject → `ready`, including before its reactivation has run (`not-ready` while deactivated, `ready` after);
  - an inactive subject, or an erased account → `ended`;
  - no member set, or a subject in no list → `not-ready`;
  - no bound account, a binding to another user ID, or a subject with no valid user ID → `not-ready`, nothing written;
  - a `jti` refused after a restart; a watermark held after a restart;
  - `sign_out` deletes both devices, succeeds on a missing account, and keeps the watermark when Synapse fails;
  - the peer-credential check on the socket.
- **Core:**
  - `verify_access_token` refuses an ID token;
  - the flag refused for a shared-realm organisation, the default community and a second tenant of the same realm, including two concurrent requests;
  - `matrix_session_exchange_url` is `null` unless the flag is on and eligible;
  - a join records a member set that lists the newcomer active.
- **Generator:** `jwt_config` only with the flag; ES256 and a public key only; `issuer` and `audiences` set; a non-Kodera issuer refused; the route only with the flag; each refusal with its mutation.
- **Real Synapse at the pinned version:**
  - the JWT login works with refresh tokens, onto an existing account and a given `device_id`;
  - it refuses a wrong `iss` or `aud`, an assertion just past 150 s and a deactivated account, and accepts one just inside 150 s;
  - an exchanged member can still sign in by SSO on the web to the same account;
  - `GET /_synapse/admin/v1/auth_providers/{provider}/users/{sub}` returns the binding the agent's `create_account` wrote;
  - the administrator device deletion ends the device's tokens and removes its pusher; deactivation does the same for every device;
  - `X-Forwarded-For` reaches the per-address limit.
- **Real Keycloak at the pinned version:** a refresh returns an ID token, for an online and an offline grant, with payload `typ` `ID`, a `jti` and an `azp`; a logout token carries payload `typ` `Logout`.
- **Room-access:** a token minted for an exchanged session, and the guard removing it after deactivation.
- **iOS, Android and desktop:**
  - first launch to a synced workspace with no browser sheet;
  - SI-03's regression: the scene going inactive during the exchange cancels nothing;
  - no request at all to any exchange URL when Core advertises none, or one outside `server_name`, or one that redirects;
  - an advertised endpoint answering `404`, `405` or a persistent `502` leads to the fallback rule;
  - a refused Matrix refresh leads to a silent re-exchange with a fresh ID token;
  - `409` keeps everything; `403` ends that homeserver only;
  - sign-out of one workspace leaves the others; sign-out without a realm grant logs both iOS devices out;
  - on iOS, the extension and the app refresh their own sessions with no lost refresh token.
- **Staging:** each revocation row, by hand.

## Open questions

Each has the test that decides it; the design is safe under either answer.

1. **Is the pinned Synapse image built with the JWT login's optional dependency?** Decided by the real-Synapse test. If not, the image gains it before the flag can be turned on.
2. **Does a JWT login onto an existing `device_id` keep that device's pushers?** Either way the client re-sets its pusher after every re-exchange.
3. **Is a new member always in a channel at first launch,** so that the agent has made their account? If the first-launch `409` rate measured on staging is high, the follow-up record on account creation is brought forward.
