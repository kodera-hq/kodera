# ADR-0027: Matrix session exchange for native clients

**Status:** Proposed
**Owner:** API seat
**Deciders:** the API seat and the security seat, on the mobile V1 plan's decision DP-B1 (backend contract B1). Fleet confirms the deployment and key-handling consequences before acceptance.

**Upon acceptance, partly supersedes [ADR-0018](0018-messaging-and-audio-rooms-in-the-pilot.md)** for two points only: its "Registration closed" bullet gains a second sign-in path that still derives from the organisation's realm (this record), and its revisit trigger "native apps need Matrix Authentication Service" is answered by this record instead. ADR-0018 stays in force for everything else, its bounded-token settings included.

## Context

A native client (iOS, Android, desktop) signs the member in to the workspace's realm with Authorization Code and PKCE (ADR-0006), and holds an access token Core accepts. To read or write a single message it then needs a **second** credential: a Matrix access token on the workspace's homeserver (`{tenant slug}.{matrix domain}`, ADR-0023). Today the only way to get one is a second interactive sign-in, Synapse's OIDC SSO, in a browser sheet:

- Synapse is a confidential OIDC client of the realm (`client_id: synapse`, PKCE, `localpart_template: {{ user.sub }}`), and password and registration are off ([`configure_synapse.py`](../../../../deploy/community/configure_synapse.py)).
- Synapse asks for an extra confirmation on any SSO redirect outside its `sso.client_whitelist`, which lists only the web callback `/espace/callback`.

This second sign-in is the root cause of the iOS P0 "no message shows in any room" (audit SI-03): the system sheet makes the scene inactive, the sync loop stops, and its cancellation tears the authentication session down before it is shown. Android probably never obtains a Matrix session at all: its Matrix client sends an `https://` callback that its browser layer refuses. Beyond those two defects, an interactive step cannot serve what the V1 needs at app start and in the background:

- **Workspace-wide sync at start** (unread counts, mentions, the Notifications tab, direct messages) needs a Matrix session before the member opens any room.
- **Several workspaces** mean one realm and one homeserver each (ADR-0006, ADR-0023): one browser sheet per workspace, again each time a refresh token lapses.
- **Push pushers** (contract B2) are registered on each homeserver with that homeserver's Matrix token.
- **Audio-room media tokens** come from the room-access service, which accepts only the member's own Matrix token ([`room_access/README.md`](../../room_access/README.md)).

Constraints that hold:

- **ADR-0003:** the internet-facing API holds no infrastructure credential. A key that can open a Synapse session for any member is such a credential, and stays on the tenant VM, as the LiveKit key does (ADR-0018).
- **ADR-0018:** accounts exist only through the organisation's realm; the localpart is the realm's stable subject; Synapse runs unmodified; access and refresh tokens are bounded (`refreshable_access_token_lifetime: 5m`, `refresh_token_lifetime: 24h`).
- **The tenant agent** makes each active member's Synapse account ahead of sign-in, bound to the realm subject through `external_ids`, and deactivates it when the member leaves, is suspended or is erased; deactivation ends every token of the account at once.
- The repository holds no trace of next-generation Matrix authentication (MSC3861), of Matrix Authentication Service, or of Synapse's `jwt_config`.

## Decision

A native client exchanges the workspace realm's OIDC access token for a Matrix session, **without any browser step**, at a new service on the tenant VM. The service signs a short-lived login assertion with a key that never leaves the VM and logs the member in through Synapse's stock JSON Web Token login (`jwt_config`, login type `org.matrix.login.jwt`). The member's realm sign-in is the only interactive step.

### The service

- **`matrix-session`**, one process per tenant VM, a sibling of room-access: it ships in Core's image, imports nothing from Django or `apps/` (it may reuse the pure verifier of `services/identity/access_tokens.py`, which imports no Django), and is published by the edge at `POST https://{server_name}/_kodera/matrix/session`, next to `/_kodera/rooms/token`. Its listener binds to the VM's internal network only.
- **Its credentials:** the private half of one ES256 signing key, generated on the VM, readable only by this process, never in Core, never in a backup (a restore generates a new key). It holds no Synapse administrator token, no Matrix account of its own, no Core credential and no LiveKit key.

### What it checks, in order

1. **Shape and rate.** A bounded body (`application/json`, at most 2 KiB), a bounded `Authorization: Bearer` (at most 16 KiB, printable ASCII). A per-credential limit applies before any verification work (see "Rate limits").
2. **The OIDC access token**, as Core verifies a customer-lane token:
   - **Issuer pinned:** exactly one configured issuer, the workspace's own realm. The token's `iss` is compared before any signature work; the key comes from that issuer's JWKS, discovered from the pinned issuer's metadata, never from the token (`jku`, `x5u`, `jwk`, `x5c` and `crit` refused). Algorithms `RS256` or `ES256` only.
   - **Audience bound:** `aud` contains the configured exchange audience, `kodera-matrix-session`. The realm adds it only to the native clients, through an optional client scope (`matrix-session`) the app requests.
   - **Client bound:** `azp` is one of `kodera-ios`, `kodera-android`, `kodera-desktop`. The console is not admitted until a decision admits it.
   - **Profile:** `typ` is `Bearer`; `sub`, `iat`, `exp` and `jti` are present; `exp` in the future and `iat` not in the future, with 30 s of leeway.
   - **Single use:** a `jti` is accepted once for the token's remaining lifetime (an in-process set; see "Security analysis" for the restart window). A client retries with a fresh token, never the same one.
   - **Live session:** the service calls the pinned issuer's `userinfo` endpoint with the presented token and requires `200` and the same `sub`. This refuses a token whose realm session was ended (a sign-out, an administrator's logout, a disabled or deleted user) even though its signature is still valid. It needs no credential of its own.
3. **The Matrix identity.** The user ID is `@{sub, lower-cased}:{server_name}`, the same one Synapse's OIDC mapping produces, so the exchange and the web's SSO sign in to **the same account**.
4. **The account exists and is active.** The exchange **never creates a Matrix account**. Stock `jwt_config` login registers a missing user, which would make an account without its `external_ids` binding (breaking that member's later SSO sign-in on the web, as `allow_existing_users` is off) and would admit a realm user who is not a member. The service therefore refuses (`403`) unless the account already exists and is not deactivated. How it reads that without an administrator token is open question 1; the must-fail test is fixed now.

### How it signs in

- It signs a login assertion: ES256, `iss` = `kodera-matrix-session`, `aud` = `synapse:{server_name}`, `sub` = the localpart, `iat`, `nbf`, `exp` = 60 s later, a random `jti`.
- It calls `POST /_matrix/client/v3/login` itself, on the VM's internal network (`http://synapse:8008`), with `type: org.matrix.login.jwt`, the assertion, `refresh_token: true`, the derived `device_id` and the requested display name. **The assertion never leaves the VM** and is never returned.
- It forwards the caller's address, as the edge gave it, in `X-Forwarded-For`, on the one listener that trusts it. Otherwise Synapse's per-address login limit (`rc_login.address`) would count every member of the tenant as one address.
- It returns Synapse's answer, reduced to the fields below, with `Cache-Control: no-store`.
- Synapse is configured by the generator with `jwt_config: {enabled: true, algorithm: ES256, secret: <the public key, PEM>, subject_claim: sub, issuer: kodera-matrix-session, audiences: ["synapse:{server_name}"]}`. The generator refuses any other algorithm, a symmetric secret, a private key in `secret`, or a missing `issuer` or `audiences`.

### `device_id`

- The client sends an **`installation_id`**: 16 to 32 random bytes, base64url, made once per installation and per issuer and kept in that issuer's vault. When the access token carries the issuer-signed `kodera_device_id` claim, the service uses that claim instead and ignores the body's value.
- The service derives `device_id = "KDR" + base32(SHA-256(issuer ‖ sub ‖ installation))[:26]`. A client cannot name an arbitrary device (another member's, or one of its own web devices); the same installation always lands on the same device, so a re-exchange neither multiplies devices nor loses its pushers, and room-access's LiveKit identity `{user_id}|{device_id}` stays stable.
- `initial_device_display_name` is 1 to 64 printable characters, generic product wording chosen by the app ("Kodera iOS"); it never carries the person's name.

### Initial display name

The agent creates accounts without a display name; until now the first SSO sign-in set it from `given_name` (`display_name_template`, then `update_profile_information: false`). After the first exchange of an account whose display name is unset or equal to its localpart, the service sets it from the token's `given_name`, with the member's own new Matrix token, never again afterwards. No extra privilege is needed.

### Refresh and re-exchange

- Synapse's token lifetimes are unchanged: access 5 minutes, refresh 24 hours, rotated on use.
- On `401` with `soft_logout`, the client calls `POST /_matrix/client/v3/refresh`. If the refresh is refused, it re-exchanges silently with a current realm access token. It **never** opens a browser for Matrix.
- Only when the realm session itself is gone does the member sign in again, once, to the realm.

### Revocation

| Event | What ends the Matrix session |
|---|---|
| Sign-out on the device | The client calls `POST /_matrix/client/v3/logout` with its Matrix token (Synapse deletes the device, its tokens and its pushers), wipes that issuer's vault entry, then ends the realm session. |
| Member removed, suspended, or account deleted | The agent deactivates the account (ADR-0018, with erase for an erasure): every token dies at once, and any later exchange is refused (`403`). |
| Realm session ended while the member stays active (an administrator's logout, a password reset, a lost phone) | Synapse's back-channel logout reaches only sessions it opened by SSO, not these. **Required before any production tenant:** the native clients' back-channel logout URL points to this service; it verifies the logout token (signature, pinned `iss`, `aud` a native client, the back-channel `events` claim, no `nonce`, single-use `jti`) and has the devices it derived for that `(issuer, sub)` deleted through the tenant agent, which already holds the administrator account (open question 2). The service records `(issuer, sub, sid, device_id)` for this, never a token. Until it lands, the exposure is bounded by an idle refresh token's 24 h, and the next exchange is refused at once by the `userinfo` check. |

### Rate limits

- One presented credential: 10 requests per rolling minute, counted before verification.
- One subject: 10 exchanges per rolling 10 minutes, counted after verification and before Synapse is called. This keeps a looping client below Synapse's own per-account login limit (`rc_login.account`: a burst of 5, then about one per 5.5 minutes), which would otherwise lock the member out of every new device.
- Beyond either limit: `429 {"error": "rate_limited", "retry_after_s": n}` with `Retry-After: n`. The limits cannot be turned off; the counts are this process's, which is the tenant's.

### Logging

- Never logged: the `Authorization` header, any access, refresh or logout token, the login assertion, the `installation_id`, the request or response body, an upstream error's raw text.
- Logged: the outcome code, the `device_id`, the issuer's host, and the first 12 hex characters of `SHA-256(jti)`, so that an operator can correlate one exchange without holding anything replayable. The Matrix user ID appears only on refusals at warning level, as Synapse's own logs already carry it.
- An upstream failure is logged by type and status only (no `exc_info` that could embed a header).

### Availability and fallback

- **Feature flag:** `KODERA_MATRIX_SESSION_EXCHANGE`, off by default. When it is off, the service is not started, Synapse has no `jwt_config`, and the edge answers `404` on the route.
- **Discovery:** when it is on, `/.well-known/matrix/client` carries `"io.kodera.matrix_session": {"version": 1, "endpoint": "https://{server_name}/_kodera/matrix/session"}`. A client uses the exchange only when the key is present.
- **Fallback:** while the native SSO path still ships, a client falls back to it on a missing key, `404` or repeated `503`. It never falls back on `401`, `403` or `429`, whose causes an SSO sign-in would not cure. Contract B13 (native callbacks in `sso.client_whitelist`) keeps that fallback usable.

## API contract

The service is not part of the Core contract, as room-access is not. Once implemented, this fragment becomes its own contract file under `packages/api-contract/`.

```yaml
openapi: 3.1.0
info:
  title: Kodera Matrix session exchange
  version: 1.0.0
  description: >-
    Served on each tenant's homeserver origin. Exchanges the workspace realm's OIDC access token
    for a Matrix session on that homeserver. Native clients only; no CORS.
servers:
  - url: https://{server_name}/_kodera/matrix
    variables:
      server_name: {default: example.kodera.io}
paths:
  /session:
    post:
      operationId: exchangeMatrixSession
      security: [{realmAccessToken: []}]
      requestBody:
        required: true
        content:
          application/json:
            schema:
              type: object
              additionalProperties: false
              required: [installation_id]
              properties:
                installation_id:
                  type: string
                  pattern: '^[A-Za-z0-9_-]{22,43}$'
                  description: 16 to 32 random bytes, base64url without padding. Ignored when the token carries kodera_device_id.
                initial_device_display_name:
                  type: string
                  minLength: 1
                  maxLength: 64
      responses:
        '200':
          description: The Matrix session on this homeserver.
          headers:
            Cache-Control: {schema: {const: no-store}}
          content:
            application/json:
              schema:
                type: object
                additionalProperties: false
                required: [user_id, device_id, access_token, refresh_token, expires_in_ms, homeserver_url]
                properties:
                  user_id: {type: string, examples: ['@3f0c…:example.kodera.io']}
                  device_id: {type: string, pattern: '^KDR[A-Z2-7]{26}$'}
                  access_token: {type: string}
                  refresh_token: {type: string}
                  expires_in_ms: {type: integer, minimum: 1}
                  homeserver_url: {type: string, format: uri}
        '400': {$ref: '#/components/responses/Error'}   # malformed
        '401': {$ref: '#/components/responses/Error'}   # unauthenticated: one answer for every token reason
        '403': {$ref: '#/components/responses/Error'}   # forbidden: no account, or a deactivated one
        '413': {$ref: '#/components/responses/Error'}   # body too large
        '415': {$ref: '#/components/responses/Error'}   # not application/json
        '429':
          description: rate_limited
          headers:
            Retry-After: {schema: {type: integer, minimum: 1}}
          content:
            application/json:
              schema: {$ref: '#/components/schemas/Error'}
        '503': {$ref: '#/components/responses/Error'}   # unavailable: Synapse or the issuer did not answer
components:
  securitySchemes:
    realmAccessToken:
      type: http
      scheme: bearer
      bearerFormat: JWT
      description: >-
        The workspace realm's access token: pinned iss, aud containing kodera-matrix-session,
        azp in kodera-ios, kodera-android, kodera-desktop, single-use jti, live realm session.
  schemas:
    Error:
      type: object
      additionalProperties: false
      required: [error]
      properties:
        error: {enum: [malformed, unauthenticated, forbidden, too_large, unsupported_media_type, rate_limited, unavailable]}
        retry_after_s: {type: integer, minimum: 1}
  responses:
    Error:
      description: One answer per status, never the reason behind it.
      content:
        application/json:
          schema: {$ref: '#/components/schemas/Error'}
```

One answer per status: a `401` never says which check failed, and a `403` never says whether the account is missing or deactivated.

## Options considered

| Option | Why not chosen |
|---|---|
| **Exchange service on the tenant VM and Synapse `jwt_config`** (chosen) | — Synapse runs unmodified with an upstream-maintained login type; the signing key stays on the VM (ADR-0003); the shape is room-access's, already reviewed. Costs: one more small process per tenant, and revocation on a realm-only logout must be built (open question 2). |
| **Next-generation Matrix authentication (MSC3861 and its companions) with Matrix Authentication Service** | It rebuilds the authentication of every homeserver in the fleet, adds a stateful service and a database per tenant, and migrates existing sessions. It does not by itself remove the second step: the native client would sign in to the authentication service as its own provider (upstream-chained to the realm), unless that service learns to trust the realm's tokens directly. Revisit if the fleet adopts it for other reasons, or once it accepts upstream tokens by exchange. |
| **Keep interactive SSO** (with B13 and the Android callback fix) | It is the defect itself: a browser sheet per workspace, again after each lapsed refresh token, nothing possible in the background (push wake, a notification service extension), and no workspace-wide sync until the member opens a room. It stays only as the rollout fallback. |
| Realm token exchange (RFC 8693) to an audience `synapse` | Synapse is not an OIDC resource server and does not accept realm access tokens on its client API; it only signs in by redirect. |
| A custom login type in Kodera's Synapse policy module | It would place OIDC verification inside the homeserver's process and the AGPL module's repository. It would make the no-account-creation rule native, so it is the **revisit** if open question 1 cannot be answered outside Synapse. |
| A shared-secret (`HS256`) `jwt_config` | Synapse would hold a secret that can forge logins; with ES256 it holds only a public key. |
| The Core API mints the Matrix session | Core would hold a credential that opens every tenant's homeserver, which ADR-0003 forbids. |

## Security analysis

| Threat | Control | Residual |
|---|---|---|
| A token of another workspace, the staff realm or a non-native client | One pinned issuer per homeserver; `aud` contains `kodera-matrix-session`; `azp` allowlist. The assertion's `aud` is `synapse:{server_name}` and each VM has its own key, so one tenant's assertion or key opens no other homeserver. | — |
| A stolen realm access token | Single-use `jti`; live `userinfo` check; access-token lifetime of minutes; rate limits. | Within the token's lifetime, a thief who uses it first gets a session. Sender-constrained tokens (DPoP) would close this (open question 4). |
| Replay after a restart | The `jti` set is in memory. | After a restart, a token already exchanged can be exchanged again until its `exp`; the `userinfo` check still applies. |
| Replay of the login assertion | It lives 60 s, travels only on the VM's internal network, and is never returned or logged. | A process already on the VM could replay it within 60 s; such a process can also read Synapse's own secrets. |
| Signing key disclosure | Private key readable only by the service, generated on the VM, not backed up; Synapse holds only the public half. Rotation: the deploy tool writes a new key pair, rewrites `jwt_config`, restarts Synapse, then the service (assertions live 60 s, so no overlap is needed). | Blast radius: logins on that one homeserver, the same as the agent's administrator token already on the VM. |
| Account creation for a non-member | The exchange refuses a missing or deactivated account (`403`); must-fail test. | Depends on open question 1's mechanism. |
| Device hijack by a chosen `device_id` | `device_id` is derived by the service from `(issuer, sub, installation)`; the client never names it. | — |
| Revocation gaps | Device logout; account deactivation by the agent; `userinfo` refusal of the next exchange; back-channel logout to device deletion (required before production). | Until back-channel deletion lands: at most 24 h of an idle refresh token, and an active device that keeps refreshing stays signed in until the member's account changes (open question 3). |
| Login floods and lock-outs | Per-credential and per-subject limits below Synapse's per-account limit; client address forwarded for Synapse's per-address limit. | — |
| Secrets in logs | The logging rule above; a test captures every log line of the suite and asserts that no token, assertion or `installation_id` appears. | — |
| Cross-site use from a browser | No CORS header is ever sent; the response is `no-store`. | — |

**Multiple realms per workspace.** A homeserver admits exactly one issuer: its workspace's realm (ADR-0006, ADR-0023). A configuration with zero or several issuers stops the process. Members of a partner organisation (ADR-0025) sign in on their own homeserver and exchange there, never here; the staff realm is never admitted. A single-channel guest whose identity is not in this homeserver's realm (`docs/specs/H2_3_BRIDGES_GUESTS_MLS.md`) cannot exchange here (open question 9). A workspace that would need two realms is a new decision.

## Consequences

### Native clients

- **One vault entry per issuer.** Each entry holds that realm's OIDC tokens, the `installation_id`, and the Matrix session of that issuer's homeserver, sealed as the existing `KDV1` vault seals the single session today. Signing out of one workspace wipes only its entry.
- **At app start,** after restoring each realm session, the client exchanges for the active workspace first and the others lazily, which gives workspace-wide sync (unreads, mentions, Notifications, direct messages) before any room is opened.
- **iOS:** the exchange replaces `MatrixSsoAuthorizerBackend` on the default path, which removes the browser sheet behind SI-03 entirely.
- **Android:** the exchange replaces the Matrix SSO path, and with it the refused `https://` callback.
- **Desktop:** the same flow through its keychain backend.
- **Web:** unchanged; adopting the exchange would end its sign-in on every reload, but it needs `console` admitted as `azp` and a CORS decision.

### Server and other contracts

- **Room-access and LiveKit:** no change. Room-access calls `whoami` with the member's Matrix token as before, and the stable `device_id` keeps the LiveKit identity stable across re-exchanges.
- **Push (B2):** a pusher is registered per homeserver with the exchanged Matrix token. A stable `device_id` lets it survive refreshes and re-exchanges. Logout and deactivation remove it, which the test plan proves.
- **Deployment:** a new service in the Community stack and in Fleet's tenant profile. The edge gets a new route; the generator gets `jwt_config` behind the flag and its mutation tests. A key-pair step is added to provisioning and rotation, and the realm template gets the `matrix-session` client scope, the audience mapper, and the native clients' back-channel logout URL.
- **Easier:** everything on the mobile V1 critical path that needs a Matrix token at start (B2 pushers, LiveKit joins, unreads, direct messages).
- **Harder:** one more process to run, monitor and rotate per tenant; a second sign-in path into Synapse to keep under test.

## Rollout

1. **This record accepted** by the API and security seats.
2. **Service, generator and edge** land with the flag off by default, with the server tests below green in CI.
3. **Local and lab stack:** the flag on; native debug builds exchange against it.
4. **Staging cell first:** one staging tenant on `staging.kodera.io` with the flag on, native builds with the exchange enabled and SSO fallback kept. Observed there: exchange success rate, p95 latency, `429` and `503` counts, and every revocation row exercised by hand.
5. **Back-channel revocation** (open question 2) landed and proven on staging.
6. **Production,** tenant by tenant through Fleet, Community included. Turning the flag off removes the well-known key, and clients fall back to SSO.
7. **Native SSO code removed** after the exchange has served every supported app version; B13 stays until then.

## Test plan

Each test must be able to fail; each refusal has a mutation that proves it.

- **Service (fakes for Synapse and the issuer):**
  - every `401` reason (wrong `iss`, `aud`, `azp`, `typ`; expired; future `iat`; `alg: none`, `HS256` with the public key, unknown `kid`, forbidden header; reused `jti`; `userinfo` refusal or `sub` mismatch) gives the one same answer;
  - `403` for a missing account (and no account created), and for a deactivated one;
  - the `device_id` derivation is stable, ignores the body when `kodera_device_id` is present, and refuses a malformed `installation_id`;
  - both rate limits with `Retry-After`; body, header and content-type bounds;
  - no CORS header on any answer;
  - the display name set once and never overwritten;
  - the log-leak capture.
- **Generator:** `jwt_config` present only with the flag; ES256 only; a public key only; `issuer` and `audiences` set; each refusal with its mutation in `check-community-deploy.py`.
- **Real Synapse at the pinned version:**
  - the JSON Web Token login works with refresh tokens; it refuses a wrong `iss`, `aud` or expired assertion, and a deactivated account;
  - a member who exchanged can still sign in by SSO on the web to the same account, and the reverse;
  - `X-Forwarded-For` reaches the per-address limit;
  - a pusher survives a refresh and a re-exchange onto the same `device_id`, and is removed by logout and by deactivation.
- **Room-access:** a token minted for an exchanged session, and the guard removing it after deactivation.
- **iOS and Android:**
  - first launch to a synced workspace with no browser sheet;
  - SI-03's regression: the scene going inactive during the exchange cancels nothing;
  - refused refresh → silent re-exchange; `403` → the access-ended state, without an SSO fallback;
  - two workspaces in two vault entries, and signing out of one leaves the other;
  - the fallback to SSO when the well-known key is absent.
- **Staging:** the revocation table, row by row.

## Open questions

1. **How the service confirms that an account exists and is active without an administrator token.** Candidates: a narrow read served by Kodera's policy module on a path the edge does not publish; or the policy module refusing a registration whose auth provider is the JSON Web Token login. If neither holds, the custom login type in the module (options table) is the fallback.
2. **The back-channel revocation channel** from this service to the tenant agent (a local queue the agent drains, or a note through Core), and Keycloak's back-channel logout behaviour for public native clients.
3. **An absolute session cap.** Synapse's `session_lifetime` would bound every session, the agent's and room-access's included; is a global cap acceptable, or is the back-channel path enough?
4. **Sender-constrained realm tokens (DPoP)** for the native clients, to close the stolen-token window.
5. **One token or two:** whether the native app's ordinary access token carries `kodera-matrix-session`, or the app requests a separate, down-scoped token for the exchange only.
6. **The web console:** whether it adopts the exchange, which needs `console` admitted and an exact-origin CORS rule like room-access's.
7. **A notification service extension's access** to the exchanged Matrix token (B2), and in which keychain access group.
8. **The pinned Synapse image** ships the JSON Web Token login's optional dependency; to verify before implementation.
9. **Single-channel guests** whose identity lives in another realm: whether they keep interactive SSO, or a second admitted issuer is decided for them.
