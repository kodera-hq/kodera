# ADR-0027: Matrix session exchange for native clients

**Status:** Proposed
**Owner:** API seat
**Deciders:** the API seat and the security seat, on the mobile V1 plan's decision DP-B1 (backend contract B1). Fleet confirms the deployment, key-handling and agent consequences before acceptance.

**Upon acceptance, partly supersedes [ADR-0018](0018-messaging-and-audio-rooms-in-the-pilot.md)** for two points only: its "Registration closed" bullet gains a second sign-in path that still derives from the organisation's realm (this record), and its revisit trigger "native apps need Matrix Authentication Service" is answered by this record instead. ADR-0018 stays in force for everything else.

## Context

A native client (iOS, Android, desktop) signs the member in to the workspace's realm with Authorization Code and PKCE (ADR-0006). It holds an access token that Core accepts, a refresh token (an offline grant in store builds) and an ID token. To read or write a single message it then needs a **second** credential: a Matrix access token on the workspace's homeserver. Today the only way to get one is a second interactive sign-in, Synapse's OIDC SSO, in a browser sheet:

- Synapse is a confidential OIDC client of the realm (`client_id: synapse`, PKCE, `subject_template` and `localpart_template` both `{{ user.sub }}`, `allow_existing_users: false`). Password sign-in and registration are off ([`configure_synapse.py`](../../../../deploy/community/configure_synapse.py), `configure`).
- Synapse asks for an extra confirmation on any SSO redirect outside its `sso.client_whitelist`, which lists only the web callback `/espace/callback`.

This second sign-in is the root cause of the iOS P0 "no message shows in any room" (audit SI-03): the system sheet makes the scene inactive, the client stops loading, and that cancellation tears the authentication session down before it is shown. Android never obtains a Matrix session: its Matrix client sends an `https://` callback that its browser layer refuses before any request leaves the device. Even with both defects fixed, an interactive step cannot serve what the V1 needs at app start and in the background:

- **Workspace-wide sync at start** (unread counts, mentions, the Notifications tab, direct messages) needs a Matrix session before the member opens any room.
- **Several workspaces** each have a homeserver, and one realm can serve several of them (below). That means one browser sheet per homeserver, and another each time a refresh token lapses.
- **Push pushers** (contract B2) are registered on each homeserver with that homeserver's Matrix token, and the iOS notification service extension reads the event with a Matrix token, in a separate process, without any interface.
- **Audio-room media tokens** come from the room-access service, which accepts only the member's own Matrix token ([`room_access/README.md`](../../room_access/README.md)).

How realms, homeservers and workspaces relate:

- **One homeserver admits exactly one realm.** A homeserver's `server_name` is `{slug}.{matrix domain}` (ADR-0023). A shared-realm workspace uses its realm's homeserver (`homeserverSlugFor` in the web client's `homeserver.ts`), so several workspaces can share one homeserver.
- **One realm can serve several homeservers.** A second tenant of an organisation reuses its organisation's realm (ADR-0006) and has its own homeserver (ADR-0023).
- **The homeserver's client API is not always on the server name.** In the `split` topology and under Fleet's `.well-known` delegation, it is on another host. In `split` that host is `matrix.{server_name}`, and the server name itself is a static web host ([`deploy/community/README.md`](../../../../deploy/community/README.md), "Topologies").

Constraints that hold:

- **ADR-0003:** the internet-facing API holds no infrastructure credential. A key that can open a Synapse session for any member is such a credential. It stays on the tenant VM, as the LiveKit key does (ADR-0016, restated by ADR-0018).
- **ADR-0018:** accounts exist only through the organisation's realm; the localpart is the realm's stable subject; Synapse runs unmodified; tokens are bounded. The generator sets `refreshable_access_token_lifetime: 5m` and `refresh_token_lifetime: 24h`, and `rc_login.account` to a burst of 5 refilled at 0.003 per second, about one every 5.5 minutes (`configure_synapse.py`, `RATE_LIMITS`).
- **The tenant agent** holds the homeserver's administrator token and the member set in force (ADR-0016). It makes the account of each active member it joins to a channel, bound to the realm subject through `external_ids` under the homeserver's one SSO provider (`Synapse.create_account`, `tenant_agent/synapse.py`). It deactivates the account when the member is held inactive, and erases it on erasure. A member in no channel, or one the member set does not yet hold, has no account until their first SSO sign-in creates one.
- **Core accepts only access tokens:** `typ` must be `Bearer` and `aud` must contain `kodera-server` (`services/identity/access_tokens.py`, `verify_access_token`). The realm adds `kodera-server` to every native token through a client-level audience mapper (`core-audience` on `kodera-ios`, `kodera-android` and `kodera-desktop`, `worker/vendor/keycloak/org-realm-template.json`).
- **The realm's native clients are public clients.** Keycloak's standard token exchange accepts requests only from confidential clients ([Keycloak, "Configuring and using token exchange"](https://www.keycloak.org/securing-apps/token-exchange)), so a native app cannot obtain a token for another audience without a second interactive grant.
- The repository holds no trace of next-generation Matrix authentication (MSC3861), of Matrix Authentication Service, or of Synapse's `jwt_config`.

## Decision

A native client exchanges a **fresh realm ID token** for a Matrix session on one homeserver, **without any browser step**, at a new service on that homeserver's tenant VM. The service asks the tenant agent to resolve the member's bound account, signs a short-lived login assertion with a key that never leaves the VM, and logs the member in through Synapse's stock JSON Web Token login (`jwt_config`, login type `org.matrix.login.jwt`). The member's realm sign-in is the only interactive step.

### The credential: the realm ID token, never an access token

The client sends the ID token its realm returned on its latest code exchange or refresh. It never sends an access token.

- **It is not valid at Core.** Its `typ` is `ID` and its `aud` is the native client itself, so Core's verifier refuses it on two counts. A tenant VM that receives it, or a thief who copies it there, can do nothing with it at Core. A negative test fixes this.
- **It needs no realm change and no new grant.** Every signed-in native client already receives one on each refresh (`scope` contains `openid`). An app upgraded with an existing grant exchanges at once, with no `invalid_scope` on a realm that is not migrated and no widened scope. A third-party issuer works if it returns an ID token on refresh, which OIDC permits but does not require (open question 2).
- **It is the established "send the ID token to your own back end" pattern.** Its audience is the app, and the exchange is the app's own back end on the homeserver. Core never receives an ID token; the exchange never receives an access token.

### Where the client sends it

The exchange URL is always `{homeserver base URL}/_kodera/matrix/session`. The client takes the base URL from its own homeserver discovery and **pins** it before it sends any credential:

- the base URL is `m.homeserver.base_url` from `GET https://{server_name}/.well-known/matrix/client`. On `404` it is `https://{server_name}`, the Matrix specification's IGNORE case;
- it is accepted only as `https`, on the default port, with no user information, path, query or fragment, on a host that is `server_name` itself or a host under it. This is the web client's rule (`isWithinServerName`). The native clients today check only that the origin is HTTPS (`IssuerAdmission.validateOrigin`), and must adopt this rule. A document that fails it is refused, and nothing is sent;
- the exchange request follows **no redirect** and uses no proxy. A `3xx` is a protocol error.

The `.well-known` document carries **no exchange URL and no feature key**. It can be served by a host that the tenant VM does not control (the static host in `split`), so it can neither advertise the exchange nor withdraw it. Whether the exchange is offered is learnt from the endpoint itself: `404` means not offered.

The response carries no homeserver URL. The client keeps using the base URL it pinned, and checks that the returned `user_id` ends in `:{server_name}`.

### The service

- **`matrix-session`**, one process per tenant VM, a sibling of room-access. It ships in Core's image and imports nothing from Django or `apps/`; it may reuse the pure verifier helpers of `services/identity/access_tokens.py`, which import no Django. The edge publishes it at `POST /_kodera/matrix/session` on the **homeserver's client-API origin**, the one that already serves `/_matrix/*` and `/_kodera/rooms/token`: `https://{server_name}` in `single`, `https://matrix.{server_name}` in `split`, and the delegated host under Fleet. Its listener binds to the VM's internal network only.
- **Its credentials:** the private half of one ES256 signing key, generated on the VM and readable only by this process. It never goes to Core and never into a backup; a restore generates a new key. The service holds no Synapse administrator token, no Matrix account, no Core credential and no LiveKit key.
- **Its one dependency on the VM:** the tenant agent's local socket (below). The flag cannot be turned on without the agent. The generator refuses `KODERA_MATRIX_SESSION_EXCHANGE=1` on a Community stack started without the `community-governance` profile, which is where the agent runs. Such a stack keeps the SSO path.

### The tenant agent's local socket

The agent already holds the administrator token, the member set in force and a durable local state. It gains a Unix socket on a volume shared only with `matrix-session`. The agent checks the peer's user ID (`SO_PEERCRED`) and serves exactly three operations. Nothing else on the VM can call them, and the edge cannot reach them.

| Operation | What the agent does, atomically in its durable state |
|---|---|
| `begin(sub, sid, iat, jti, device_id, given_name)` | Consumes the `jti` (refused if already seen, kept until `exp` plus the leeway). Refuses if `iat` is at or before the subject's `revoked_before` or the `sid`'s tombstone. Resolves the account (next section). Records `(user_id, device_id, sid)` as **issuing** under a lease of 30 s, and returns the user ID, or one of the outcomes `pending`, `ended`, `conflict`. |
| `commit(lease)` | Marks the record **live**. Refuses if the lease expired, or if a tombstone covering its subject or `sid` was written after `begin`. |
| `release(lease)` | Drops a lease whose Synapse login failed. |

### Account resolution: provider and subject, never a localpart

Synapse's JWT login resolves its subject as a **localpart** and registers a missing one. The exchange therefore never lets Synapse choose or create the account. The agent resolves it the way Synapse's OIDC sign-in does: by the homeserver's one SSO provider and the exact, case-sensitive realm subject.

1. **The member set decides eligibility.** If the member set in force holds the subject inactive or released, or the erasure ledger holds the account, the outcome is `ended`. If no member set is stored, or the set does not hold the subject at all, the outcome is `pending`: a membership that Core has just materialised reaches the agent on its next poll. The token's issuer is this homeserver's realm, so the subject is a realm account that may yet become a member.
2. **The binding decides the account.** The agent looks up `GET /_synapse/admin/v1/auth_providers/{provider}/users/{sub}`. If it finds a user ID on this server name, that is the account: if it is deactivated, the outcome is `pending` (the member set holds the subject active, so the agent is about to reactivate it), otherwise `ready`.
3. **A missing account is made now.** If no account is bound and none holds the derived localpart, the agent makes it exactly as `Synapse.create_account` does: no password, bound to `(provider, sub)`, with the display name `given_name` (an empty one is left unset). The outcome is `ready`. The member's later web SSO lands on this same account, because Synapse looks the binding up before it maps a localpart. A member with no channel yet still gets an account, which their direct messages need.
4. **A localpart held by another binding, or by none, is a conflict.** The agent never touches an existing account, so the outcome is `conflict`, logged for the operator. The web's SSO sign-in fails for this subject too (`allow_existing_users: false`), so both paths agree.

The service then signs the assertion for the **resolved** user ID's localpart. It never derives one itself.

A display name is set once, never overwritten: at creation, or for an account the agent made earlier without one, after its first `commit`. The agent's ledger records that it was set, so a name the member later cleared is not refilled.

### What the service checks, in order

1. **Shape and rate.** A bounded body (`application/json`, at most 2 KiB) and a bounded `Authorization: Bearer` value (at most 8 KiB, printable ASCII). A per-address limit applies before any verification work (see "Rate limits").
2. **The ID token:**
   - **Issuer pinned:** exactly one configured issuer, this homeserver's realm. The token's `iss` is compared before any signature work. The key comes from that issuer's JWKS, discovered from the pinned issuer's metadata, never from the token; `jku`, `x5u`, `jwk`, `x5c` and `crit` are refused. Algorithms are `RS256` or `ES256` only.
   - **Audience and party bound:** `aud` is exactly one of `kodera-ios`, `kodera-android`, `kodera-desktop` (a string, or an array of that one value), and `azp`, when present, equals it. The console is not admitted until a decision admits it.
   - **Never an access token:** `typ` is `ID` or absent; a token whose `typ` is `Bearer`, or whose `aud` contains `kodera-server`, is refused.
   - **Fresh:** `sub`, `iat`, `exp` and `jti` are present. `exp` is in the future, `iat` is at most 300 s old and not in the future (30 s leeway), and `exp − iat` is at most 600 s. `sid` is recorded when present.
3. **`begin`** at the agent, which applies single use, the revocation watermarks and account resolution.
4. **The login.** The service signs the assertion and calls Synapse, as below, with a 20 s timeout, well inside the lease.
5. **`commit`.** If the agent refuses it, the service immediately calls `POST /_matrix/client/v3/logout` with the new access token, and answers `401`. Revocation wins.

### How it signs in

- **The assertion:** ES256, `iss` = `kodera-matrix-session`, `aud` = `synapse:{server_name}`, `sub` = the resolved localpart, `iat`, `nbf`, `exp` = `iat` + 30 s, and a random `jti`. The pinned Synapse's JWT handler validates with 120 s of leeway and does not consume `jti`, so an assertion is accepted for up to about **150 s** after issuance. The test plan pins both edges of that window.
- **The call:** the service calls `POST /_matrix/client/v3/login` itself, on the VM's internal network (`http://synapse:8008`). The body has `type: org.matrix.login.jwt`, the assertion, `refresh_token: true`, the derived `device_id` and the requested device display name. **The assertion never leaves the VM** and is never returned.
- **The client's address:** the service forwards the address the edge gave it in `X-Forwarded-For`, on the one listener that trusts it (`x_forwarded` on port 8008). Otherwise Synapse's per-address limit (`rc_login.address`) would count every member of the tenant as one address.
- **The answer:** Synapse's answer, reduced to the fields of the contract, with `Cache-Control: no-store`. A Synapse `429` is answered as `429` with Synapse's `retry_after_ms`, rounded up to seconds, as `Retry-After`.
- **Synapse's configuration:** the generator writes `jwt_config: {enabled: true, algorithm: ES256, secret: <the public key, PEM>, subject_claim: sub, issuer: kodera-matrix-session, audiences: ["synapse:{server_name}"]}`. It refuses any other algorithm, a symmetric secret, a private key in `secret`, or a missing `issuer` or `audiences`.

### `device_id`

- **The inputs:** the client sends an `installation_id` (16 to 32 random bytes, base64url, made once per installation and per issuer and kept in that issuer's vault entry) and a `role`: `app`, or `notifications` for the iOS notification service extension.
- **The derivation:** `device_id = "KDR" + base32(SHA-256("kodera-matrix-device/v1" ‖ server_name ‖ issuer ‖ sub ‖ installation_id ‖ role))[:26]`, each field length-prefixed. A client cannot name an arbitrary device, whether another member's or one of its own web devices. The same installation always lands on the same device on each homeserver, so a re-exchange neither multiplies devices nor loses its pushers, and room-access's LiveKit identity `{user_id}|{device_id}` stays stable.
- **The display name:** `initial_device_display_name` is 1 to 64 printable characters of generic product wording chosen by the app ("Kodera iOS"). It never carries the person's name.

### Refresh, re-exchange and processes

- **Lifetimes are unchanged:** Synapse's access token lives 5 minutes, its refresh token 24 hours, rotated on use.
- **Each refresh chain has exactly one owner process.** A refresh token is single-use, and a lock held across iOS processes in a shared container is unsafe: the system terminates a suspended process that holds one. So the iOS app and its notification service extension never share a chain:
  - the **app** owns the `app` device's session, its realm grant and its pushers;
  - the **extension** owns a separate `notifications` device session. The app exchanges it on the extension's behalf, at sign-in and whenever the app finds it missing or lapsed, and writes it to the shared keychain access group. From then on only the extension refreshes it, and it never holds a realm credential. If the extension finds its session lapsed (no push for 24 hours), it shows the generic notice that B2 already specifies and marks the session for the app to re-exchange.
  - Android handles pushes in the app's own process and the desktop host has one process; each serialises its refreshes in process.
- **Matrix `401` with `soft_logout`:** the owner calls `POST /_matrix/client/v3/refresh`.
- **A refused refresh:** the app refreshes its realm grant to obtain a fresh ID token, then re-exchanges silently. Every exchange attempt uses a new ID token, never a cached one, because each `jti` is accepted once. A `401` from the exchange never counts toward Core's rule that ends the realm session after repeated `401`s.
- **The realm grant itself refused:** the member signs in again, once, to the realm. Matrix never opens a browser on the exchange path.

### Revocation

Revocation is decided at the agent, in its durable state, and it **wins every race** with issuance:

- **A tombstone comes first.** Every revocation first writes a tombstone: `revoked_before[sub]` set to the event's time for a subject-wide revocation, or `revoked_sid[sid]` for one realm session. Only then are devices deleted.
- **The deletions:** the agent deletes every **live** device recorded for that subject or `sid` through the administrator API. For every **issuing** record it waits until the lease expires, then deletes that device by its ID; the deletion succeeds whether or not the login has completed.
- **An open lease loses.** A `commit` after the tombstone is refused, so the service logs the new device out itself. A service that restarts between login and `commit` leaves an expired lease, and the agent deletes that device too.
- **Older ID tokens are refused.** `begin` refuses any ID token issued at or before the watermark, so a copied token cannot be exchanged after the revocation.

| Event | What ends the Matrix sessions |
|---|---|
| **Sign-out of a workspace on the device** | For each homeserver that no other signed-in workspace of the same issuer still uses, the owner calls `POST /_matrix/client/v3/logout` (Synapse deletes the device, its tokens and its pushers), and the app also logs out the `notifications` device. Only when the issuer's last workspace is signed out does the client revoke the realm refresh token (RFC 7009, which ends an offline grant too) and end the realm session. Sibling workspaces on the same realm or homeserver stay signed in. |
| **Member removed, suspended, or account deleted** | The member set holds the subject inactive. The agent deactivates the account, which ends every token at once, and sets `revoked_before[sub]`; a later exchange answers `access-ended`. Erasure also erases (ADR-0018). |
| **"Sign this person out everywhere"** (an administrator, or a lost phone) | A Kodera action, not a realm console click. The worker revokes the person's realm sessions **and offline grants** of the native clients through the per-realm service account (ADR-0006), then Core sends a subject-wide `matrix_sessions_revoke` command to the agent of every homeserver of that realm. This path does not depend on back-channel logout. |
| **Realm session ended at the realm** (logout elsewhere, a session expiry, a password change that ends sessions) | The native clients' `backchannel.logout.url` points to **Core**, which is one endpoint for the whole realm. Core validates the logout token (OpenID Back-Channel Logout 1.0 §2.6): pinned `iss`; `aud` one of the native clients; `iat` within 120 s and `exp` when present; the back-channel `events` claim; no `nonce`; a single-use `jti`; and `sid`, `sub` or both. It then sends `matrix_sessions_revoke {sub?, sid?, at}` to the agent of **every homeserver of that realm**. With a `sid`, the agent revokes only the devices recorded under that `sid`, the ones whose latest exchange used that realm session, so another phone of the same person stays signed in. With only a `sub`, it revokes all of the subject's exchanged devices. Core holds no new credential for this. |
| **Offline grant still valid after a realm logout** | A logout at the realm does not end an offline grant, and a refreshed offline grant still yields ID tokens. The guarantee is therefore stated for the Kodera actions above, which revoke offline grants too. A realm-console logout alone leaves the device able to re-exchange; this is the documented residual, and the operator runbook names the Kodera action. |

The residual delay is the agent's poll interval, the time before `matrix_sessions_revoke` reaches the agent. Until the command arrives, an exchanged device keeps refreshing, and an ID token issued before the logout can still be exchanged while it is fresh (at most 300 s). The ended realm session itself yields no new ID token. Once the tombstone is written, both stop. Deactivation needs no command: it reaches the agent through the member set.

### Rate limits

- **Per client address, before verification:** 30 requests per rolling minute.
- **Per subject, after verification and before Synapse is called:** a burst of 4, then one every 10 minutes (0.00167 per second). Synapse's per-account bucket is a burst of 5 refilled at 0.003 per second. The exchange therefore never takes more than 4 of its 5 burst slots, nor more than about 56 % of its refill, which leaves the web's SSO sign-ins and a second device room. A first launch on iOS uses 2 of the 4: the `app` device and the `notifications` device.
- **Beyond either limit:** `429` `rate-limited`, with `Retry-After`. Synapse's own `429` is passed on with its interval. The limits cannot be turned off; each process counts its own homeserver.

### Logging

- **Never logged:** the `Authorization` header, any ID, access, refresh or logout token, the login assertion, the `installation_id`, the request or response body, or an upstream error's raw text.
- **Logged:** the `X-Request-Id`, the outcome type, the `device_id`, the issuer's host, and the first 12 hex characters of `SHA-256(jti)`. These let an operator correlate one exchange without holding anything replayable. The Matrix user ID appears only on refusals at warning level, as Synapse's own logs already carry it.
- **Upstream failures** are logged by type and status only, with no `exc_info` that could embed a header.

### Availability and fallback

- **Feature flag:** `KODERA_MATRIX_SESSION_EXCHANGE`, off by default and per tenant VM. When it is off, the service is not started, Synapse has no `jwt_config`, and the edge answers `404` on the route. Turning it off withdraws the exchange immediately, whatever a static `.well-known` says.
- **The client's choice:** it tries the exchange first. Only a `404` (not offered), or a `502`, `503` or `504` that persists after its `Retry-After` back-off, sends it to the fallback. It never falls back on `401`, `403`, `409` or `429`, whose causes an SSO sign-in would not cure.
- **The fallback is interactive SSO, and only where it works.** It is offered only behind a visible "Open messages" action, never at app start or in the background, and only on a platform where all of the following have merged:
  - **Synapse:** B13, the native callbacks in `sso.client_whitelist` (branch `fix/community-native-sso-whitelist-and-turn`);
  - **iOS:** the scene-lifecycle fix that stops the sign-in sheet from cancelling the first load (branch `fix/ios-matrix-sso-scene-inactive`);
  - **Android:** the Matrix callback fix, without which the browser layer refuses the callback before any request (branch `fix/android-matrix-callback-and-back`).

  B13 alone fixes neither client. A platform without its fix shows "messages are not available yet" with a retry, never a broken sheet.

## API contract

The service is not part of the Core contract, as room-access is not. Once implemented, this fragment becomes its own contract file under `packages/api-contract/`. Its errors follow the repository's convention: RFC 9457 problem documents served as `application/problem+json`, with `request_id` and `X-Request-Id` on every answer. Its new `type` values (`account-pending`, `access-ended`, `account-conflict`, `exchange-unavailable`) are added to `docs/api/CONVENTIONS.md` §6 under that document's rule when the contract file lands. The others reuse Core's existing types.

```yaml
openapi: 3.1.0
info:
  title: Kodera Matrix session exchange
  version: 1.0.0
  description: >-
    Served on each tenant homeserver's client-API origin, the origin that serves /_matrix/*.
    Exchanges a fresh realm ID token of a native client for a Matrix session on that homeserver.
    Native clients only; no CORS; no redirect is ever followed by a client.
servers:
  - url: '{homeserver_base_url}/_kodera/matrix'
    description: >-
      homeserver_base_url is the client's pinned discovery result (m.homeserver.base_url, or
      https://{server_name} on a 404), https on the default port, on server_name or a host under it.
    variables:
      homeserver_base_url: {default: 'https://example.kodera.io'}
paths:
  /session:
    post:
      operationId: exchangeMatrixSession
      security: [{realmIdToken: []}]
      parameters:
        - {in: header, name: X-Request-Id, required: false, schema: {type: string, pattern: '^[A-Za-z0-9_-]{8,62}$'}}
      requestBody:
        required: true
        content:
          application/json:
            schema:
              type: object
              additionalProperties: false
              required: [installation_id, role]
              properties:
                installation_id:
                  type: string
                  pattern: '^[A-Za-z0-9_-]{22,43}$'
                  description: 16 to 32 random bytes, base64url without padding, per installation and issuer.
                role: {enum: [app, notifications]}
                initial_device_display_name: {type: string, minLength: 1, maxLength: 64}
      responses:
        '200':
          description: The Matrix session on this homeserver. The client checks user_id ends in ':{server_name}'.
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
                  user_id: {type: string, examples: ['@3f0c…:example.kodera.io']}
                  device_id: {type: string, pattern: '^KDR[A-Z2-7]{26}$'}
                  access_token: {type: string}
                  refresh_token: {type: string}
                  expires_in_ms: {type: integer, minimum: 1}
        '400': {$ref: '#/components/responses/Problem'}   # malformed-request
        '401': {$ref: '#/components/responses/Problem'}   # unauthenticated: one answer for every token reason, and for a revoked lease
        '403': {$ref: '#/components/responses/Problem'}   # access-ended (terminal) or account-conflict (operator)
        '404':
          description: >-
            The exchange is not offered on this homeserver (flag off). Served by the edge; the body is
            not a problem document. The client may use the interactive fallback where it is available.
        '409': {$ref: '#/components/responses/Retryable'} # account-pending: retry after Retry-After
        '413': {$ref: '#/components/responses/Problem'}   # payload-too-large
        '415': {$ref: '#/components/responses/Problem'}   # unsupported-media-type
        '429': {$ref: '#/components/responses/Retryable'} # rate-limited, or Synapse's own limit
        '431': {$ref: '#/components/responses/Problem'}   # Authorization header over 8 KiB
        '503': {$ref: '#/components/responses/Retryable'} # exchange-unavailable: agent, Synapse or issuer keys unreachable
components:
  securitySchemes:
    realmIdToken:
      type: http
      scheme: bearer
      bearerFormat: JWT
      description: >-
        A realm ID token: pinned iss; aud exactly one native client id; typ ID or absent, never Bearer;
        iat at most 300 s old; single-use jti. An access token is always refused.
  headers:
    XRequestId:
      required: true
      schema: {type: string, maxLength: 64}
      description: Same semantics as Core's X-Request-Id; also in the problem document's request_id.
  schemas:
    Problem:
      type: object
      required: [type, title, status, request_id]
      properties:
        type:
          enum:
            - https://kodera.io/problems/malformed-request
            - https://kodera.io/problems/unauthenticated
            - https://kodera.io/problems/access-ended
            - https://kodera.io/problems/account-conflict
            - https://kodera.io/problems/account-pending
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
| `409` `account-pending` | retry with a fresh ID token after `Retry-After` (5 to 30 s), with back-off, for up to 10 minutes, then stop until the next app start or a tap on Retry | "Your workspace is being prepared" with a Retry action. **Never** "access ended", and nothing is wiped. |
| `403` `access-ended` | wipe this homeserver's Matrix session and pushers only | "You no longer have access to this workspace" |
| `403` `account-conflict` | keep the realm session; no retry | "Ask your workspace administrator" |
| `401` | one retry with a fresh ID token; then the realm grant is refreshed or the member signs in to the realm again | the ordinary realm sign-in, only if the realm grant is gone |
| `404`, persistent `5xx` | the fallback rule above | "Open messages", or "not available yet" with Retry |
| `429` | wait `Retry-After` | nothing, unless the wait exceeds a few seconds: "Try again in a moment" |

`401` never says which check failed. `403` says only whether the end is terminal or needs an administrator, and the caller learns that only about their own subject.

## Options considered

| Option | Why not chosen |
|---|---|
| **Exchange service on the tenant VM, Synapse `jwt_config`, the realm ID token as credential, and the agent resolving the account** (chosen) | Synapse runs unmodified with an upstream-maintained login type. The signing key stays on the VM (ADR-0003). The credential that reaches the VM is useless at Core. The account binding and the revocation state live where the administrator token already is. Costs: one more small process per tenant, a local socket on the agent, and a Core back-channel endpoint. |
| The realm **access token**, with `kodera-matrix-session` added by an optional client scope | The token would still carry `kodera-server`, because the native clients' audience mapper is client-level and unconditional. Every tenant VM would then receive bearer tokens valid at Core, across all of the person's shared-realm organisations. It also breaks rollout: an unmigrated realm, or a third-party issuer, answers `invalid_scope`, and an existing grant cannot widen its scope at refresh. |
| **Keycloak standard token exchange (RFC 8693)** to a Matrix-only audience | Keycloak admits token exchange only from confidential clients; the native clients are public. A confidential requester on the VM would first need the user's token sent to it, which is the very problem. It is also absent from third-party issuers. |
| A second, Matrix-only OIDC client per platform | It needs a second authorization grant, which is a second interactive sheet: the defect itself. |
| **Sender-constrained access tokens (DPoP)** | A copied token would be useless without the device's key, and the stolen-token window would close. But neither Core nor the native OIDC libraries support DPoP today, and third-party issuers vary. **Revisit** as hardening (open question 6). |
| **Next-generation Matrix authentication (MSC3861) with Matrix Authentication Service** | It rebuilds the authentication of every homeserver in the fleet, adds a stateful service and a database per tenant, and migrates existing sessions. It also does not remove the second step by itself, unless the service learns to trust realm tokens directly. **Revisit** if the fleet adopts it for other reasons. |
| **Keep interactive SSO** (with B13 and the two client fixes) | It is the defect itself: a sheet per homeserver, again after each lapsed refresh token, nothing in the background, no workspace-wide sync. It stays only as the rollout fallback, under the conditions above. |
| A custom login type in Kodera's Synapse policy module | It would place OIDC verification inside the homeserver's process and the AGPL module. The agent's resolution makes it unnecessary. |
| A shared-secret (`HS256`) `jwt_config` | Synapse would hold a secret that can forge logins; with ES256 it holds only a public key. |
| The Core API mints the Matrix session, or a ticket the VM trusts | Core would hold a key that opens every tenant's homeserver, which ADR-0003 forbids. |

## Security analysis

| Threat | Control | Residual |
|---|---|---|
| A credential sent to the VM is replayed at Core | Only ID tokens are admitted: `typ` `ID` or absent, `aud` a native client, never `kodera-server`. Core refuses ID tokens (`typ` and `aud`). A negative test runs at both ends. | — |
| The credential is sent to a foreign host | The base URL is pinned to `server_name` or a host under it, over HTTPS on the default port. No redirect is followed, no proxy is used, and the URL never comes from a server-supplied field. | A compromised DNS zone of the tenant's server name is out of scope, as it already is for Matrix. |
| A token of another realm, the staff realm or a non-native client | One pinned issuer per homeserver; `aud` and `azp` allowlist. The assertion's `aud` is `synapse:{server_name}` and each VM has its own key, so one tenant's assertion or key opens no other homeserver. | — |
| The wrong account is opened | The account is resolved by the exact `(provider, sub)` binding; the localpart is never derived. An unbound or differently bound localpart is a `conflict`. The exchange never lets Synapse register. | — |
| A non-member gets an account | Eligibility is the member set in force at the agent. A subject the set does not hold is `pending`, not served. | — |
| A stolen ID token | Single-use `jti`, durable at the agent; `iat` at most 300 s old; revocation watermarks; rate limits. | Within its lifetime, a thief who uses it first gets one session per homeserver of that realm, because `jti` stores are per VM. DPoP would close this (open question 6). |
| Replay after a restart | The `jti` set and the leases are in the agent's durable state, not in memory. | — |
| Replay of the login assertion | It lives 30 s plus Synapse's 120 s leeway, travels only on the VM's internal network, and is never returned or logged. | A process already on the VM could replay it within about 150 s; such a process can also read Synapse's own secrets. |
| Signing key disclosure | The private key is readable only by the service, generated on the VM and never backed up; Synapse holds only the public half. Rotation: the deploy tool writes a new key pair, rewrites `jwt_config`, restarts Synapse, then the service. Assertions live at most 150 s, so no overlap is needed. | Blast radius: logins on that one homeserver, the same as the agent's administrator token already on the VM. |
| Device hijack by a chosen `device_id` | The service derives `device_id` from `(server_name, issuer, sub, installation, role)`; the client never names it. | — |
| Revocation racing issuance | A tombstone first; leases; a refused `commit` logs the device out; expired leases are swept. | — |
| An offline grant outliving a realm logout | Kodera's sign-out and "sign out everywhere" revoke offline grants and send subject-wide revocation. | A realm-console logout alone does not; this is documented in the operator runbook. |
| Back-channel logout reaching one VM only | Core receives the notification for the whole realm and fans it out to every homeserver of that realm. | The agent's poll interval. |
| Login floods and lock-outs | Per-address and per-subject limits that stay inside Synapse's account bucket; the client's address is forwarded; Synapse's `429` is passed on. | — |
| Secrets in logs | The logging rule above. A test captures every log line of the suite and asserts that no token, assertion or `installation_id` appears. | — |
| Cross-site use from a browser | No CORS header is ever sent; the response is `no-store`. | — |
| The local socket used by another process | A dedicated volume; the peer's user ID is checked; three operations only; the edge cannot route to it. | — |

**Multiple realms per workspace.** A homeserver admits exactly one issuer, the realm whose subjects its accounts are bound to. A configuration with zero or several issuers stops the process. Members of a partner organisation (ADR-0025) exchange on their own homeserver, never here. The staff realm is never admitted. A single-channel guest whose identity is in another realm (`docs/specs/H2_3_BRIDGES_GUESTS_MLS.md`) cannot exchange here (open question 7). A homeserver that would need two realms is a new decision.

## Consequences

### Native clients

- **Vault: one entry per issuer, Matrix sessions keyed inside it.** An issuer's entry holds the realm grant, the `installation_id`, and a map from `(server_name, user_id)` to that homeserver's Matrix session(s): the `app` session and its pusher IDs, and on iOS the `notifications` session in the extension's keychain access group.
  - **Sealing:** each Matrix session is sealed with additional authenticated data that binds the issuer, the server name and the user ID. The current `KDV1` codec binds `(organisationId, deviceId)` and refuses a non-UUID, so this needs a new codec version. A `KDV1` entry is migrated once, on first open.
  - **Switching workspace** no longer wipes the vault: today's wipe on an organisation change in `AppSessionModel` goes.
  - **Signing out of one workspace** wipes only the homeservers and the issuer that no other signed-in workspace uses, as the revocation table says.
- **At app start,** after restoring each realm grant, the client exchanges or refreshes for the active workspace's homeserver first and for the others lazily. This gives workspace-wide sync (unreads, mentions, Notifications, direct messages) before any room is opened.
- **iOS:** the exchange replaces `MatrixSsoAuthorizerBackend` on the default path, which removes the sheet behind SI-03. The app owns the realm grant and the `app` session; the extension owns only its `notifications` session.
- **Android:** the exchange replaces the Matrix SSO path and its refused callback.
- **Desktop:** the native Rust host performs the exchange over IPC and keeps the sessions in its keychain backend. The WebView's `connect-src` and the absence of CORS keep it out of the page.
- **Web:** unchanged. Adopting the exchange would need `console` admitted and a CORS decision (open question 8).

### Server and other contracts

- **The tenant agent** gains the local socket, the resolution, the leases, the tombstones, the display-name ledger and the `matrix_sessions_revoke` command. These are Agent API contract changes.
- **Core** gains the realm-wide back-channel logout endpoint and its fan-out to the agents of a realm's homeservers. It also gains the "sign out everywhere" action, through the worker's per-realm service account; that account must be allowed to revoke offline grants. Core never receives an ID token on any other path, and its verifier keeps refusing them.
- **Room-access and LiveKit:** no change. Room-access calls `whoami` with the member's Matrix token as before, and the stable `device_id` keeps the LiveKit identity stable.
- **Push (B2):** the `app` session registers the pusher on each homeserver. A stable `device_id` lets the pusher survive a refresh. A client re-sets its pusher, idempotently, after every re-exchange; logout and deactivation remove it. The `notifications` device has no pusher.
- **Deployment:**
  - a new service in the Community stack (only with the agent) and in Fleet's tenant profile;
  - an edge route on the homeserver's client-API origin, in `Caddyfile` and `Caddyfile.split`;
  - `jwt_config` behind the flag in the generator, with its mutation tests;
  - a key-pair step in provisioning and rotation;
  - in the realm template, the native clients' `backchannel.logout.url` set to Core's endpoint, with `backchannel.logout.session.required`. No new client scope is needed.
- **Easier:** everything on the mobile V1 critical path that needs a Matrix token at start: B2 pushers and the extension, LiveKit joins, unreads, direct messages.
- **Harder:** one more process to run, monitor and rotate per tenant; an agent that now answers a local socket; a second sign-in path into Synapse to keep under test.

## Rollout

1. **This record accepted** by the API and security seats, with Fleet's confirmation.
2. **Service, agent socket, generator, edge and Core back-channel endpoint** land with the flag off by default, with the server tests below green in CI.
3. **Local and lab stack:** the flag on; native debug builds exchange against it.
4. **Staging cell first:** one staging tenant on `staging.kodera.io` with the flag on, in both `single` and `split` topologies. Native builds have the exchange enabled; the fallback is offered only on platforms whose fixes have merged.
   - **Observed there:** exchange success rate, p95 latency, the counts of `409`, `429` and `503`, and every revocation row exercised by hand, including a logout during issuance.
   - **Upgrade check:** a build upgraded over an existing signed-in grant exchanges without signing in again.
5. **Production,** tenant by tenant through Fleet, Community included, the flag per tenant VM. Turning a tenant's flag off answers `404` at once, and clients take the fallback rule.
6. **Native SSO code removed** once the exchange has served every supported app version. B13 and the two client fixes stay until then.

## Test plan

Each test must be able to fail; each refusal has a mutation that proves it.

- **Service, with fakes for Synapse, the issuer and the agent:**
  - every `401` reason gives the one same answer: wrong `iss`, `aud` or `azp`; an access token (`typ: Bearer`, or `aud` containing `kodera-server`); expired; `iat` too old or in the future; `exp − iat` too long; `alg: none`; `HS256` with the public key; unknown `kid`; a forbidden header; a reused `jti`;
  - `409`, `403 access-ended` and `403 account-conflict` map from the agent's outcomes, each with `request_id` and `X-Request-Id`;
  - a refused `commit` logs the new device out and answers `401`;
  - the `device_id` derivation is stable, separates `role`, `server_name` and issuer, and refuses a malformed `installation_id`;
  - both rate limits with `Retry-After`; Synapse's `429` passed on; the body, header (`431`) and content-type bounds;
  - no CORS header on any answer; the log-leak capture.
- **Agent:**
  - resolution by `(provider, sub)`;
  - a subject the member set does not hold → `pending`, and no account made;
  - inactive, released or erased → `ended`;
  - an unbound or differently bound localpart → `conflict`, and the account untouched;
  - a missing account made with its binding and display name;
  - a durable `jti` across a restart;
  - tombstone before deletion; an issuing device deleted after its lease; an expired, uncommitted lease swept after a restart;
  - `sid`-scoped revocation leaves the other device; a subject-wide one leaves none;
  - the peer-credential check on the socket.
- **Core:**
  - an ID token is refused by `verify_access_token`;
  - the back-channel endpoint refuses each invalid logout token per §2.6;
  - a valid logout token fans out to every homeserver of its realm.
- **Generator:**
  - `jwt_config` only with the flag; ES256 and a public key only; `issuer` and `audiences` set;
  - the flag refused without the agent's profile;
  - the route present in both Caddyfiles on the Matrix origin;
  - each refusal with its mutation in `check-community-deploy.py`.
- **Real Synapse at the pinned version:**
  - the JWT login works with refresh tokens;
  - it refuses a wrong `iss` or `aud`, an assertion just past 150 s, and a deactivated account, and it accepts one just inside 150 s;
  - a member who exchanged can still sign in by SSO on the web to the same account, and the reverse;
  - `X-Forwarded-For` reaches the per-address limit;
  - the per-account bucket is never exhausted by the exchange's own limit;
  - a pusher survives a refresh, is re-set idempotently after a re-exchange, and is removed by logout and by deactivation.
- **Real Keycloak at the pinned version:**
  - a refresh returns an ID token, for an online grant and for an offline one;
  - a back-channel logout token reaches Core for a public native client, with `sid`;
  - after "sign out everywhere", the offline grant refuses to refresh.
- **Room-access:** a token minted for an exchanged session, and the guard removing it after deactivation.
- **iOS, Android and desktop:**
  - first launch to a synced workspace with no browser sheet;
  - SI-03's regression: the scene going inactive during the exchange cancels nothing;
  - a refused Matrix refresh leads to a silent re-exchange with a fresh ID token;
  - `409` shows "being prepared" and recovers without a wipe; `403 access-ended` ends that homeserver only;
  - a foreign or redirecting base URL is refused before any credential is sent;
  - two workspaces on one realm and one homeserver, and two homeservers on one realm: signing out of one leaves the others;
  - on iOS, the extension refreshes its own session while the app refreshes its own, with no lost refresh token;
  - the fallback offered only behind "Open messages", and only on a platform whose fix has merged.
- **Staging:** the revocation table, row by row, in `single` and `split`.

## Open questions

Each question has the test that decides it, and the design is safe under either answer.

1. **Does a back-channel logout reach Core for the public native clients, with `sid`?** Decided by the Keycloak test above. If it does not, the "sign out everywhere" action and deactivation still revoke, and no new exchange succeeds once the realm session's last ID token is older than 300 s. But a device that keeps refreshing its Matrix session stays signed in after a realm-initiated logout until one of those actions, or a session cap (question 5). That residual is then stated in the runbook, and Core's endpoint is still built so that it serves the row once the test passes.
2. **Does a third-party issuer return an ID token on refresh?** Decided per issuer by the same refresh test in the Community preflight. If it does not, the client exchanges only with the ID token of an interactive realm sign-in, and asks for one when its Matrix refresh lapses: still a single sign-in, never a second one.
3. **Is the pinned Synapse image built with the JWT login's optional dependency?** Decided by the real-Synapse test. If it is not, the image gains it before the flag can be turned on.
4. **Does Synapse keep a device's pushers across a JWT login onto that existing `device_id`?** Decided by the pusher test. Either way the client re-sets its pusher after every re-exchange, so the answer changes no behaviour.
5. **An absolute session cap.** Synapse's `session_lifetime` would bound every session, the agent's and room-access's included. Is a global cap wanted on top of the revocation paths above?
6. **Sender-constrained tokens (DPoP)** for the native clients, to close the stolen-token window.
7. **Single-channel guests** whose identity lives in another realm: whether they keep interactive SSO, or a second admitted issuer is decided for them.
8. **The web console:** whether it adopts the exchange, which needs `console` admitted and an exact-origin CORS rule like room-access's.
