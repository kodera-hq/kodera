# ADR-0027: Matrix session exchange for native clients

**Status:** Accepted
**Owner:** API seat
**Deciders:** the API seat and the security seat, on the mobile V1 plan's decision DP-B1 (backend contract B1). Fleet confirms the deployment, key-handling and agent consequences before acceptance. Accepted on 2026-12-10 by the product owner, on the API and security seats' review and with the Fleet owner's answers on the service's process identity and the public key, with the changes in "Acceptance" below.

**Partly supersedes [ADR-0018](0018-messaging-and-audio-rooms-in-the-pilot.md)** for two points only: its "Registration closed" bullet gains a second sign-in path that still derives from the organisation's realm (this record), and its revisit trigger "native apps need Matrix Authentication Service" is answered by this record instead. ADR-0018 stays in force for everything else.

## Acceptance

Accepted on 2026-12-10 with these changes, each also folded into the section it changes:

- **The client-API host is recorded at enablement.** The operator records it when turning the exchange on for a tenant. Core validates it as the client checks the URL: `https`, a bare host (no port, user information, path, query or fragment), equal to or under the tenant's `server_name`.
- **The problem types have their own registry section.** The service's four `type` values are registered in their own section, as the Agent API's are. `docs/api/CONVENTIONS.md` §6 stays Core's registry and keeps matching Core's enum.
- **No URL while the service is not serving.** `matrix_session_exchange_url` is also `null` while the agent's latest exchange-status report is not "serving", or is stale (received more than 5 minutes ago, on Core's clock). Core therefore advertises the URL only while the latest report is serving and fresh. The report covers the agent's socket, not the edge: it bounds the window after the socket stops (at most 5 minutes after the last serving report) but does not prove that the route is present when Core answers. A client can also send a token to a URL it read earlier. In both cases the edge's access log redacts `Authorization` on both paths whether or not the route is present (IC-11).
- **"Confirmed stopped" is defined (IC-2).** A tenant is confirmed stopped when Core received its first not-serving report, after the flag went off, at least 15 minutes ago, its latest report is not-serving and at most 5 minutes old, and no serving report came in between. Ages are measured on Core's clock at receipt. For a VM that is gone, an audited operator override stands in for the reports and keeps the floor, counted from the later of the flag going off and the override. The rule covers the realm's deleted tenants.
- **The iOS `notifications` session ships with push (B2).** It is not part of this record's staging gate. Until the notification service extension ships, iOS exchanges no `notifications` session.
- **The vault migrates on first launch,** as "Consequences" says, not lazily.
- **The service runs under its own process identity.** `matrix-session` gets a dedicated user ID that no other process on the VM shares. The agent's peer check relies on it.
- **The public key is given to Synapse as a file,** if the pinned Synapse accepts that form (open question 1's test settles it). Otherwise it is given inline. In both forms it is exactly one SubjectPublicKeyInfo P-256 `PUBLIC KEY` PEM block, and the generator's self-test enforces that. The file holds only the public key and is separate from the agent's key directory, which is never mounted into Synapse.
- **The `device_id` is stable across re-exchanges, and never reappears with another encryption identity (IC-17).** Native clients encrypt end to end in v1, in confidential rooms. A re-exchange must therefore land on the same device, and a device that returns after the staleness sweep returns with the same encryption identity.

## Context

A native client (iOS, Android, desktop) signs the member in to the workspace's realm with Authorization Code and PKCE (ADR-0006). It holds an access token that Core accepts, a refresh token (an offline grant in store builds) and an ID token. To read or write a single message it then needs a **second** credential: a Matrix access token on the workspace's homeserver. Today the only way to get one is a second interactive sign-in, Synapse's OIDC SSO, in a browser sheet:

- Synapse is a confidential OIDC client of the realm (`client_id: synapse`, `subject_template` and `localpart_template` both `{{ user.sub }}`, `allow_existing_users: false`). Password sign-in and registration are off ([`configure_synapse.py`](../../../../deploy/community/configure_synapse.py), `configure`).
- Synapse asks for an extra confirmation on any SSO redirect outside its `sso.client_whitelist`, which lists only the web callback `/espace/callback`.

This second sign-in is the root cause of the iOS P0 "no message shows in any room" (audit SI-03): the system sheet makes the scene inactive, the client stops loading, and that cancellation tears the authentication session down. Android never obtains a Matrix session: its browser layer refuses the Matrix client's `https://` callback. Even with both defects fixed, an interactive step cannot serve what the V1 needs at app start and in the background: workspace-wide sync (unreads, mentions, the Notifications tab, direct messages), push pushers (contract B2) registered with each homeserver's Matrix token, the iOS notification service extension reading an event in a separate process, and audio-room media tokens, which room-access mints only for the member's own Matrix token ([`room_access/README.md`](../../room_access/README.md)).

Facts this record relies on:

- **Realms and homeservers.** A homeserver admits exactly one realm; its `server_name` is `{slug}.{matrix domain}` (ADR-0023). One realm can serve several homeservers: an organisation's second tenant reuses its realm (ADR-0006) and has its own homeserver. Shared-realm organisations (`Organisation.shared_realm`) and the default community share one realm and one homeserver across organisations. Core records each tenant's `realm` (`Tenant` in the Core contract).
- **Clients learn the homeserver from Core.** The Core contract derives `server_name` from the tenant's `slug`, which `getTenant` and `listTenants` return to every member (`org_member` included).
- **ADR-0003:** the internet-facing API holds no infrastructure credential. A key that can open a Synapse session for any member is such a credential; it stays on the tenant VM, with the tenant agent, which already holds the homeserver's administrator token.
- **The tenant agent** holds the homeserver's administrator token and the member set in force (ADR-0016). `released_subjects` is a subset of `active_subjects`: Core computes it as the subjects that were inactive and are active again (`released = was_inactive & active`, `apps/engine_intents/services.py`), and the agent reactivates their accounts. The agent manages exactly one Matrix account per subject, `@{subject lowercased}:{server_name}` (`Synapse.user_id`); it creates, deactivates, reactivates and erases that account only (`Synapse.converge`, `tenant_agent/synapse.py`). It creates the account, bound to the subject through `external_ids`, for an active member it joins to a channel. An invited join already records a member set (`acceptInvitation`, `apps/orgs/invitations.py`; `redeem_link`, `apps/workspaces/moderation.py`). A first owner's claim does not (`consumeOwnerClaim`, `apps/orgs/claim_consumption.py`), and Core sends an agent no member set while the organisation's head revision is 0 (`_ensure_latest`, `apps/engine_intents/services.py`): the founding owner of a dedicated-realm workspace is listed in no set until a second member joins.
- **Core accepts only access tokens:** the payload `typ` must be `Bearer` and `aud` must contain `kodera-server` (`verify_access_token`, `services/identity/access_tokens.py`).
- **The realm's native clients are public clients** (`kodera-ios`, `kodera-android`, `kodera-desktop` in `worker/vendor/keycloak/org-realm-template.json`). Keycloak's standard token exchange accepts requests only from confidential clients ([Keycloak, "Configuring and using token exchange"](https://www.keycloak.org/securing-apps/token-exchange)), so a native app cannot obtain a token for a narrower audience without a second interactive grant. The realm's token lifespan is 300 s (`accessTokenLifespan`); a Keycloak ID token lives as long.
- **Synapse lifetimes:** `refreshable_access_token_lifetime: 5m`, `refresh_token_lifetime: 24h`, and `rc_login.account` a burst of 5 refilled at 0.003 per second (`configure_synapse.py`, `RATE_LIMITS`).

## Decision

A native client exchanges a **fresh realm ID token** for a Matrix session on one homeserver, **without any browser step**, at a new service on that homeserver's tenant VM. The service asks the tenant agent whether the subject is an active member with an existing bound account; only then does the agent sign a short-lived login assertion for that one account, with a key that only the agent holds, and the service logs the member in with it through Synapse's stock JSON Web Token login (`jwt_config`, login type `org.matrix.login.jwt`). The member's realm sign-in is the only interactive step.

### Scope of v1

V1 is deliberately small. It is offered only where **all** of the following hold; everywhere else the client keeps the interactive SSO path, and sends no credential to any exchange.

1. **The issuer is a Kodera-operated Keycloak realm.** A third-party or self-hosted identity provider (the Community stack's `KODERA_AUTH_TRUST`) is out of scope.
2. **The realm is dedicated, and this is the only homeserver of that realm with the exchange on.** Shared-realm organisations and the default community are out of scope.
3. **The member already has the account the agent manages, bound to their subject.** The exchange never creates an account.
4. **Core advertises the exchange for that tenant.** Nothing else enables it.

Everything this record does not decide is listed under "Out of scope for v1".

### The credential: the realm ID token, never an access token

The client sends the ID token returned by a refresh it forces for this one request (or by the code exchange it has just made), and sends each ID token once. The platform's grant store may keep the latest ID token inside its serialised grant (Android's `AppAuthBackend` does); it is never reused for a second exchange. It never sends an access token.

- **It is not valid at Core.** Its payload `typ` is `ID` and its `aud` is the native client, so Core's verifier refuses it on two counts. A negative test fixes this.
- **It needs no realm change and no new grant.** Keycloak returns an ID token on every refresh while the grant's scope holds `openid`, which every native grant does. An app upgraded over an existing grant exchanges at once.
- **The service checks it as a Keycloak ID token**, separating the two `typ` values that Keycloak sets:
  - *JOSE header:* `alg` is `RS256` or `ES256`; `kid` names exactly one key of the pinned issuer's JWKS, discovered from that issuer's metadata, never from the token; `typ`, when present, is `JWT`; `jku`, `x5u`, `jwk`, `x5c`, `crit` and `b64` are refused.
  - *Payload:* `iss` is the pinned issuer, compared before any signature work; `typ` is exactly `ID`, so Keycloak's access (`Bearer`), refresh (`Refresh`) and logout (`Logout`) tokens are refused, and a token with no payload `typ` is refused; an `events` claim is refused; `aud` is exactly one of `kodera-ios`, `kodera-android`, `kodera-desktop` (a string, or an array of that one value), and `azp` is present and equal to it; `sub`, `iat`, `exp` and `jti` are present with strict types; `exp` is in the future, `iat` is at most 300 s old and not in the future (30 s leeway), and `exp − iat` is at most 600 s.

### Where the client sends it: only where Core says

- **Core advertises the URL.** The `Tenant` resource gains a read-only `matrix_session_exchange_url`, `null` unless the exchange is on for that tenant, the tenant meets the scope above, Core has recorded a member set for its organisation, and the agent's latest exchange-status report says the service is serving and was received at most 5 minutes ago, on Core's clock. Its value is `https://{the tenant's Matrix client-API host}/_kodera/matrix/session`, written by Core from the host the operator records when turning the exchange on (`https`, a bare host with no port, user information, path, query or fragment, equal to or under the tenant's `server_name`), never from `.well-known` or from `server_name` alone. The sign-out endpoint is that URL followed by `/sign-out`.
- **The client uses that URL and nothing else.** It reads it from its authenticated `getTenant` or `listTenants` answer and also checks it: `https`, the default port, no user information, query or fragment, on `server_name` or a host under it. **When the field is `null` or absent, or fails that check, the client sends no credential anywhere** and uses the interactive path where it works ("Availability and fallback").
- **The request follows no redirect and uses no proxy.** An advertised endpoint that answers outside this contract (a `3xx`, a `404` or `405`, or a `502`, `503` or `504` that persists through the client's back-off, "Availability and fallback") is treated as unavailable. The credential then reached only the tenant's own edge, where it is valid nowhere else.

### One exchange-enabled homeserver per realm

An ID token's audience is the native client, not a tenant, and Keycloak cannot narrow it for a public client (Context). Any homeserver that admits the realm and runs the exchange would therefore accept the same token. V1 makes that set one homeserver:

- **Core enforces it when the flag is set.** The exchange is a per-tenant desired-state flag, set by a staff operation, never by a customer. Core refuses it for a tenant whose organisation is `shared_realm` or the default community, and for a second non-deleted tenant on the same realm; a database constraint (unique `realm` among tenants with the flag on) holds the rule under concurrency.
- **The VM enforces the rest.** The service admits exactly one issuer, its own realm. A sibling tenant of the same realm cannot turn the flag on, so it runs no service and has no route.

Binding the credential to one tenant, so that a realm with several homeservers can use the exchange, is a follow-up decision.

### The service

- **`matrix-session`**, one process per tenant VM, a sibling of room-access. It ships in Core's image and imports nothing from Django or `apps/`. The tenant's edge publishes it on the **homeserver's client-API origin**, the one that serves `/_matrix/*` and `/_kodera/rooms/token`, at `POST /_kodera/matrix/session` and `POST /_kodera/matrix/session/sign-out`, only while the flag is on. Its listener binds to the VM's internal network.
- **It holds no credential.** No signing key, no Synapse administrator token, no Matrix account, no Core credential and no LiveKit key. It parses attacker-supplied tokens, so it is given nothing that could sign a login on its own.
- **The signing key belongs to the tenant agent:** the private half of one ES256 key, generated on the VM, readable only by the agent's process, never sent to Core and never backed up; a restore generates a new key. The agent already holds the administrator token, which can open a session for any account; the key gives it no power it lacks.
- **Its one dependency on the VM:** the tenant agent's local socket.

### The tenant agent's local socket

The agent gains a Unix socket on a volume shared only with `matrix-session`. It checks the peer's user ID (`SO_PEERCRED`): `matrix-session` runs under a dedicated user ID that no other process on the VM shares. It serves two operations. Nothing else on the VM can call them, and the edge cannot reach them. Each runs atomically against the agent's durable local state.

| Operation | What the agent does | Answer |
|---|---|---|
| `admit(sub, jti, exp, iat, device_id)` | Consumes `jti` (refused if already seen; kept until `exp` plus 60 s). Refuses when `iat` is not later than the sign-out watermark of `device_id` plus 30 s. Then resolves the account (next section), signs the login assertion for it under the signing rule below, and records `device_id` with its user ID and the time of this `admit` in the exchanged-device ledger. | `ready` with the user ID and the assertion; or `not-ready`, `ended`, `replayed`, `signed-out`, `unavailable` (Synapse did not answer a lookup) |
| `sign_out(sub, jti, exp, device_ids)` | Consumes `jti` as above. Writes a watermark, the current time, for each device ID (kept 15 minutes, longer than any admissible ID token). Then deletes each device of the subject's bound account through the administrator API, and confirms through the same API that neither the device nor a pusher it registered remains; a device or account that is already absent is success. | `done` only once every listed device and its pushers are confirmed absent; otherwise `unavailable` (the watermarks stay) |

**The signing rule.** The agent signs an assertion only inside a `ready` answer, for the localpart of the user ID it has just resolved, and only when that localpart is a canonical lowercase UUID (every subject of a Kodera-operated Keycloak realm is one), equals the lowercased `sub` passed to `admit`, and is neither the agent's own account (`kodera-agent`) nor room-access's (`kodera-rooms`). Any other localpart is `not-ready`, logged for an operator, and no assertion is produced. No other operation signs anything.

**The exchanged-device ledger** is durable agent state: one entry per `KDR…` device the agent has admitted, with its user ID and the time of its last successful `admit`. It drives the two sweeps under "Revocation in v1". An entry is removed only once its device is confirmed absent.

### Eligibility and the account: current membership, the agent's one account

`admit` answers `ready` only for the account the agent's own lifecycle manages, so that deactivation and erasure always reach the account the exchange opened.

1. **Eligibility is the member set in force.** The subject must be in `active_subjects`. When the agent's last successful pull from Core is older than 10 minutes (twenty ordinary polls), `admit` answers `unavailable` instead of trusting a set it can no longer refresh. `released_subjects` is never consulted: every released subject is also active, so a reinstated member is eligible. A subject in `inactive_subjects`, or whose account is in the erasure ledger, is `ended`. A subject in no list, or any subject while no member set is stored, is `not-ready`.
2. **The account is `Synapse.user_id(sub)`,** the one the agent creates, deactivates, reactivates and erases. A subject with no such user ID is `not-ready`.
3. **It must already exist and be bound to the subject.** The agent looks up `GET /_synapse/admin/v1/auth_providers/{provider}/users/{sub}` under the homeserver's one SSO provider. If it returns exactly that user ID, the account is the member's. If it returns nothing, the account does not exist yet: `not-ready`. If it returns another user ID, the outcome is `not-ready` and the mismatch is logged for an operator: v1 never opens an account the lifecycle does not manage.
4. **The account must be active.** A deactivated account of an active member is about to be reactivated: `not-ready`.

The service uses the assertion `admit` returned, as it is; it can neither sign nor alter one. The exchange creates no account, sets no display name and writes nothing to Synapse except the login itself. A member without an account gets one the existing ways: the agent creates it when it joins them to a channel, or their first interactive sign-in does.

### What the service does, in order

1. **Shape and rate.** A bounded body (`application/json`, at most 2 KiB) and a bounded `Authorization: Bearer` value (at most 8 KiB, printable ASCII; a longer one is `431 header-too-large`). The per-address limit applies before any verification work.
2. **The ID token,** checked as above.
3. **The per-device lock.** The service derives the `device_id` and holds an in-process lock on it until it answers; the sign-out takes the locks of both devices it ends, in a fixed order. The exchange and the sign-out of one device never interleave.
4. **`admit`** at the agent.
5. **The login.** The per-subject limit is charged here, only now that a login will be attempted. The service presents the agent's assertion to Synapse, with a 20 s timeout.

The sign-out runs steps 1 to 3, then `sign_out` for the installation's `app` and `notifications` devices. It answers `204` only on `done`, and `503` otherwise: it never answers `204` while a device it owns, or a pusher of one, survives.

The agent's outcomes map to answers: `ready` to the login; `not-ready` and `signed-out` to `409 account-not-ready`; `ended` to `403 access-ended`; `replayed` to `401`; `unavailable` to `503 exchange-unavailable`. For `signed-out`, `Retry-After` is `max(1, watermark + 31 − min(now, iat))` seconds, measured on the VM's clock against the refused token's `iat`, so that the fresh ID token the client fetches after waiting clears the margin even when the realm's clock lags the VM's by up to the admitted 30 s.

**`Retry-After` on every retryable answer.** Every `409`, `429` and `503`, on both routes, carries it, in whole seconds, at least 1:

- `409 account-not-ready` from `not-ready`: **30**, one ordinary poll of the agent; from `signed-out`: the formula above.
- `503 exchange-unavailable`, for every cause (the agent, Synapse or the issuer's keys unreachable, a stale member set, an unknown login outcome) and for `/sign-out`'s `503`: **15**.
- `429`: the seconds until the limit that refused the request next admits one, or Synapse's own value rounded up ("How it signs in").

### How it signs in

- **The assertion,** signed by the agent: ES256, `iss` = `kodera-matrix-session`, `aud` = `synapse:{server_name}`, `sub` = the resolved localpart, `iat`, `nbf`, `exp` = `iat` + 30 s, and a random `jti`. The pinned Synapse validates with 120 s of leeway and does not consume `jti`, so an assertion is accepted for up to about **150 s**. The test plan pins both edges of that window.
- **The call:** `POST /_matrix/client/v3/login` on the VM's internal network (`http://synapse:8008`), with `type: org.matrix.login.jwt`, the assertion, `refresh_token: true`, the derived `device_id` and the requested device display name. **The assertion never leaves the VM** and is never returned.
- **The client's address:** the edge overwrites `X-Forwarded-For` with the peer address it accepted, as it does for Synapse; the service takes the address from that header only, uses it for its own per-address limit, and forwards it on the listener that trusts it (`x_forwarded` on port 8008), so Synapse's per-address limit counts members separately.
- **The answer:** Synapse's answer reduced to the contract's fields, with `Cache-Control: no-store`. A Synapse `429` is passed on, its `retry_after_ms` rounded up to seconds as `Retry-After`.
- **Synapse's configuration:** the tenant profile's generator writes `jwt_config: {enabled: true, algorithm: ES256, secret: <the public key>, subject_claim: sub, issuer: kodera-matrix-session, audiences: ["synapse:{server_name}"]}` only while the flag is on. The public key's form follows the real-Synapse test (open question 1): a file when the pinned Synapse accepts one, otherwise inline. In both forms the generator's self-test requires exactly one SubjectPublicKeyInfo P-256 `PUBLIC KEY` PEM block. The file holds only the public key, apart from the agent's key directory, which is never mounted into Synapse. It refuses another algorithm, a symmetric secret, a private key in `secret`, a missing `issuer` or `audiences`, and an issuer outside the Kodera-operated Keycloak.
- **An unknown outcome.** If the login times out, the service answers `503` and delivers nothing. Should Synapse complete the login later, the device holds tokens that nobody has received; it is inert, and the staleness sweep deletes it at the latest 24 hours after its `admit`.

### `device_id`

- **The inputs:** the client sends an `installation_id` (16 to 32 random bytes, base64url, made once per installation and per issuer, kept in that issuer's vault entry) and a `role`: `app`, or, with B2, `notifications` for the iOS notification service extension.
- **The derivation:** `device_id = "KDR" + base32(SHA-256("kodera-matrix-device/v1" ‖ server_name ‖ issuer ‖ sub ‖ installation_id ‖ role))[:26]`, each field length-prefixed. A client cannot name another member's device or one of its own web devices. The same installation lands on the same device on each homeserver, so a re-exchange neither multiplies devices nor changes room-access's LiveKit identity `{user_id}|{device_id}`.
- **The display name:** `initial_device_display_name`, 1 to 64 printable characters of generic product wording chosen by the app ("Kodera iOS"), never the person's name.

### Refresh, re-exchange and processes

- **Lifetimes are Synapse's, unchanged:** an access token lives 5 minutes; a refresh token lapses after 24 hours unused and is rotated on use. The exchange issues nothing longer-lived than the interactive path does, and the staleness sweep ends an exchanged device 24 hours after its last `admit` however it is used ("Revocation in v1").
- **Re-exchange before the sweep:** the app re-exchanges each of its sessions, silently and onto the same `device_id`, once that session's last exchange is 20 hours old: at app start, on return to the foreground, and from the platform's background work (iOS background refresh, Android periodic work, the desktop host's timer). Each re-exchange is a new `admit`, so the membership is re-checked at least daily.
- **Each refresh chain has one owner process.** A refresh token is single-use, and a lock held across iOS processes is unsafe (the system terminates a suspended process that holds one). The iOS **app** owns the `app` session, the realm grant and the pushers. With B2, the **extension** owns a separate `notifications` session: the app exchanges it on the extension's behalf, with its own fresh ID token, and writes it to the shared keychain access group; from then on only the extension refreshes it, and it holds no realm credential. If it finds its session lapsed, it shows B2's generic notice and marks the session for the app to re-exchange. Until B2 ships the extension, iOS exchanges no `notifications` session. Android handles pushes in the app's process and the desktop host has one process; each serialises its refreshes in process.
- **Matrix `401` with `soft_logout`:** the owner calls `POST /_matrix/client/v3/refresh`.
- **A refused Matrix refresh, or a token refused without `soft_logout`** (a swept or deleted device): the app refreshes its realm grant for a fresh ID token and re-exchanges silently. **Every re-exchange re-checks current membership at the agent.** A `401` from the exchange never counts toward Core's rule that ends the realm session after repeated `401`s.
- **The realm grant refused:** the member signs in again, once, to the realm.

### Revocation in v1

V1 adds no revocation channel from the realm. Exchanged sessions end through the membership, through the device's own sign-out, and through a 24-hour bound, all three enforced by the agent.

| Event | What ends the Matrix sessions |
|---|---|
| **Membership ends:** removal, suspension, departure, account deletion | The next member set holds the subject inactive. From the moment the agent stores it, `admit` answers `ended` and signs nothing for the account. The agent deactivates `user_id(sub)`, which ends every token and device of that account; the deactivation re-sweep below removes any device a login already in flight created; erasure also erases the account (ADR-0018). Because v1 opens only that account, this reaches every exchanged session. From then on the exchange answers `403 access-ended`. |
| **Workspace sign-out on the device** | The sign-out rule below. For an exchanged session: the agent writes the watermarks, then deletes the installation's `app` and `notifications` devices, which removes their tokens and pushers. An exchange already holding the device lock finishes first and its device is then deleted; one that arrives later carries an ID token issued before the watermark and is refused (`409`, nothing issued). Only this device on this homeserver ends: another device of the member, and the member's other workspaces, stay signed in. The client signs out of a homeserver only when no other signed-in workspace on the same device uses it. |
| **Realm-level events:** a logout elsewhere, a lost phone, "sign out everywhere", a revoked grant | **Not propagated in v1.** No new exchange succeeds once the realm yields no fresh ID token, and the staleness sweep removes every exchanged device at the latest 24 hours after its last `admit`. This is weaker than the interactive path in its first hours: a realm logout reaches an SSO device through back-channel logout (`backchannel_logout_enabled`, `configure_synapse.py`) while the browser's realm session lives (1800 s idle, 10 h at most, `org-realm-template.json`), and reaches it no more after that. The residual, a session that outlives a realm-level revocation by up to 24 hours, is accepted by the security seat with this record; propagation is a follow-up. |

**The staleness sweep (guarantee).** On every pass of its loop, flag on or off, the agent deletes each device in the exchanged-device ledger whose last successful `admit` is older than 24 hours, and drops the entry once the device is confirmed absent. It holds the device's entry while it deletes it, so an `admit` for the same device waits for the deletion to finish and its login lands after it; a fresh `admit` resets the clock, so the sweep never deletes a device admitted in the last 24 hours. **An exchanged device, with its tokens and pushers, therefore outlives its last successful `admit` by at most 24 hours plus one pass, while the agent's administrator calls succeed (IC-13).** This bounds a realm-level revocation, a session opened with a stolen ID token on an installation the thief chose, an inert device left by an unknown login outcome, and every exchanged session left behind when the flag is turned off. Should the ledger ever be lost (a restore), the agent's first pass deletes every `KDR…` device of every account it manages, found through the administrator API, before `admit` answers `ready` again. The client's re-exchange at 20 hours keeps a session in use from being swept.

**The deactivation re-sweep (guarantee).** Deactivation alone can miss a login in flight: Synapse deletes the account's devices before it sets the deactivated flag, and `Synapse.converge` skips an account that is already deactivated. So, for each account it deactivates, the agent durably records a pending re-sweep before it sends the deactivation, stamps it when it first sees the account deactivated (its call's answer, or the state found after a lost answer or a restart) and, on its first pass at least 170 s after that stamp (the assertion's 150 s acceptance window plus the service's 20 s login timeout), deletes every device of that account again, without skipping it for being deactivated, and leaves its ledger entries to the staleness sweep (IC-14). **Ordering:** (a) the agent stores the member set that holds the subject inactive before it starts the deactivation, and `admit` signs nothing for the account from then on, so every assertion for it was signed before the deactivation started; (b) Synapse checks the deactivated flag before it registers a device, so a login that registers one after Synapse's own device sweep passed that check before the flag was set, at the latest when the deactivation completed; (c) the re-sweep runs at least 170 s after that completion, longer than the assertion's whole acceptance window plus the service's timeout. A device the exchange created therefore survives a membership's end by at most 170 s plus one pass; the real-Synapse test pins (b) and the overlap.

**The sign-out rule.** To sign a workspace out on this device, the client ends every Matrix session it stores for that homeserver, each by the route that owns it, before it signs out of the realm:

1. **A session the exchange issued** (a `KDR…` device), while Core advertises the URL and the realm grant yields a fresh ID token: `POST …/sign-out` with the installation's `installation_id`. Only `204` counts as done; `204` means that each of the installation's derived devices, and every pusher it registered, is confirmed absent.
2. **Every other session, and any session that route cannot reach:** an interactive SSO session from the fallback; any session when Core advertises no URL (the flag is off, or was rolled back), the endpoint is unavailable, `/sign-out` still answers `503` after one retry, or the realm grant is gone. The client calls `POST /_matrix/client/v3/logout` with that session's own access token, expired or not, and sends no separate pusher removal: Synapse's logout accepts a known expired token and deletes that device with the pushers it registered. Only `200`, or `401` `M_UNKNOWN_TOKEN` without `soft_logout` (the device is already gone), counts as done (IC-15). With B2, on iOS the app first claims the extension's keychain entry, so the extension cannot rotate the chain in between.
3. **Until each session is done,** the client keeps a sealed sign-out intent that holds only what the outstanding call and its step-2 fallback need: the stored binding fields (`issuer`, `subject` and `homeserver`), plus, for an exchanged session, the `installation_id` **and** that session's own Matrix access token (and with B2, the claimed extension session's access token) so step 2 remains live even if the subject's realm grant is gone or replaced — never the realm grant itself — or, for a non-exchanged session, that session's own Matrix access token. The client retries each intent at every start and when the network returns, and drops it only once done. Everything else is wiped at once, and the member sees the workspace signed out. **A pending intent is never dropped.** Before any new exchange on this installation for that issuer (for any account, with the same or a rotated `installation_id`), the client completes every pending sign-out intent of that issuer; each touches only the devices or tokens it names. **An intent is bound to the `issuer`, `subject` and `homeserver` stored inside the sealed intent itself** (replay never infers the subject or homeserver from whichever vault entry is current): its `/sign-out` is sent only to that `homeserver` with a fresh ID token of that same `issuer` and `subject`. A `204` obtained with another subject's grant, or from another homeserver, never completes it. When that subject's realm grant is gone (including after a second subject's realm sign-in replaces the issuer-keyed vault entry's grant), the intent falls to the sign-out rule's step 2 and logs out with the sealed session access token(s) it kept, or it stays pending until step 2 succeeds. A new sign-in may complete its realm sign-in, but no Matrix exchange starts until those intents are done. While one cannot complete (offline, or a session in step 2 whose `/logout` has not yet succeeded), the workspace shows that sign-out is finishing, with Retry. Sign-out follows the rule that the `installation_id` and the encryption store are kept or discarded together (IC-17): a sign-out that wipes the encryption store also retires the `installation_id`, after its own `/sign-out` intent is sealed with the old one.

### Rate limits

- **Per client address, before verification:** sized so that one office address can start the day (at least 40 requests a minute, IC-7), on the address the edge set.
- **Per subject, after verification, before `admit`:** 30 per rolling minute.
- **Per subject, charged only when a login is attempted:** a burst of 4, then one every 10 minutes. Synapse's per-account bucket is a burst of 5 refilled at 0.003 per second, so the exchange never takes more than 4 of its 5 slots, nor more than about 56 % of its refill. A `not-ready` answer costs nothing here. A first iOS launch uses 1 (`app`), and 2 with B2 (`app` and `notifications`).
- **Beyond any limit:** `429` with `Retry-After`. The limits cannot be turned off.

### Logging

- **Never logged:** the `Authorization` header, any ID, access or refresh token, the login assertion, the `installation_id`, a request or response body, or an upstream error's raw text.
- **Logged:** the `X-Request-Id`, the outcome type, the `device_id`, the issuer's host, and the first 12 hex characters of `SHA-256(jti)`. The Matrix user ID appears only on refusals, at warning level. An account binding mismatch is logged for an operator with the user IDs only.
- **Upstream failures** are logged by type and status, with no `exc_info` that could embed a header.
- **The edge's access log** redacts the `Authorization` header on both paths, `/_kodera/matrix/session` and `/_kodera/matrix/session/sign-out`, whether or not the route is present (a request can arrive after the route is removed), and records no request body; the log-leak test captures the edge's log with the service's and the agent's (IC-11).

### Availability and fallback

- **The flag** is Core's per-tenant desired state, converged by Fleet onto the VM: when it is off, the service is not started, Synapse has no `jwt_config`, the edge has no route and Core advertises no URL. Turning it off takes effect at Core immediately; a client that still calls the URL meets an unavailable endpoint and falls back. The agent keeps its ledger and sweeps with the flag off: an exchanged session left on a device ends by the sign-out rule's step 2, or by the staleness sweep within 24 hours.
- **The client tries the exchange only when Core advertises it.** It falls back when there is no URL, when the endpoint is unavailable as defined above, and on `409 account-not-ready` after its one retry. It never falls back on `401`, `403` or `429`, which an interactive sign-in would not cure.
- **The client's back-off.** A retry never comes before `Retry-After`. On `409 account-not-ready` the client retries once, after `Retry-After`, with a fresh ID token; a second `409` falls back. On a `502`, `503` or `504` of the exchange it retries at most three times: the n-th consecutive retry waits `max(R, min(60, 15 × 2^(n−1)))` seconds, where `R` is `Retry-After` (15 when the answer has none), plus a uniformly random extra of 0 to 20 % of that wait, so about 15, 30 and 60 s when `R` is 15. The 60-second cap bounds only the client's own exponential delay: a longer `Retry-After` is always honoured. A fourth consecutive `502`, `503` or `504` makes the endpoint unavailable, and the client falls back. On `429` it waits `Retry-After` and retries, with no fallback. On `/sign-out` a `503` gets one retry after `Retry-After`, with a fresh ID token; a second `503` moves that session to the sign-out rule's step 2. A background re-exchange follows the same waits and never shows the fallback; the session it could not renew is retried at the next app start or return to the foreground.
- **The fallback is interactive SSO, and only where it works.** It is offered only behind a visible "Open messages" action, never at app start or in the background, and only on a platform where all of the following have merged: B13, the native callbacks in `sso.client_whitelist` (branch `fix/community-native-sso-whitelist-and-turn`); on iOS, the scene-lifecycle fix that stops the sign-in sheet from cancelling the first load (branch `fix/ios-matrix-sso-scene-inactive`); on Android, the Matrix callback fix (branch `fix/android-matrix-callback-and-back`). A platform without its fix shows "Messages are not available yet" with Retry, never a broken sheet.

## Out of scope for v1 — follow-up ADR

Each item keeps the interactive path, or the behaviour of today, until a follow-up record decides it.

- **Third-party and self-hosted identity providers,** including the Community stack. Their token profiles (no payload `typ`, optional `jti`, longer ID tokens, logout tokens signed with the same keys) need their own checks.
- **Realms with several exchange-enabled homeservers,** shared-realm organisations and the default community. They need the credential bound to one tenant.
- **Account creation by the exchange.** It needs create-only semantics in Synapse's admin API and one durable binding across the account's lifecycle.
- **Realm-initiated revocation:** back-channel logout fan-out from Core, "sign out everywhere", administrator-initiated device revocation, and offline-grant revocation. Until then the staleness sweep bounds them at 24 hours.
- **An absolute session cap** on every session (Synapse's `session_lifetime`, which would also bound the agent's and room-access's sessions), beyond the 24-hour staleness bound on exchanged devices.
- **Sender-constrained tokens (DPoP)** to close the stolen-token window.
- **The web console,** which would need `console` admitted and an exact-origin CORS rule like room-access's.

## API contract

The service is not part of the Core contract, as room-access is not. Once implemented, this fragment becomes its own contract file under `packages/api-contract/`. Its errors are RFC 9457 problem documents (`application/problem+json`) with `request_id` and `X-Request-Id`. Its new `type` values (`account-not-ready`, `access-ended`, `exchange-unavailable`, `header-too-large`) are registered in their own section when the contract file lands, as the Agent API's are. They are not added to `docs/api/CONVENTIONS.md` §6, which must equal Core's enum.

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
  - url: 'https://{client_api_host}'
    description: The tenant homeserver's client-API origin, taken from Core's matrix_session_exchange_url.
    variables:
      client_api_host: {default: example.kodera.io}
paths:
  /_kodera/matrix/session:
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
        '409': {$ref: '#/components/responses/Retryable'} # account-not-ready, Retry-After 30 (an ID token issued before this device's sign-out: the sign-out margin): one retry, then the interactive fallback where available
        '413': {$ref: '#/components/responses/Problem'}   # payload-too-large
        '415': {$ref: '#/components/responses/Problem'}   # unsupported-media-type
        '429': {$ref: '#/components/responses/Retryable'} # rate-limited, or Synapse's own limit
        '431': {$ref: '#/components/responses/Problem'}   # header-too-large: Authorization header over 8 KiB
        '503': {$ref: '#/components/responses/Retryable'} # exchange-unavailable, Retry-After 15: agent, Synapse or issuer keys unreachable, the agent's member set stale, or an unknown login outcome; back-off, fallback after the third retry
  /_kodera/matrix/session/sign-out:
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
          description: >-
            Each of the installation's app and notifications devices on this homeserver, and every pusher
            it registered, is confirmed absent (deleted now, or never existed). Never sent while one survives.
            Sessions not issued by the exchange are not covered: the client ends them with Matrix logout.
          headers:
            X-Request-Id: {$ref: '#/components/headers/XRequestId'}
        '400': {$ref: '#/components/responses/Problem'}
        '401': {$ref: '#/components/responses/Problem'}
        '413': {$ref: '#/components/responses/Problem'}
        '415': {$ref: '#/components/responses/Problem'}
        '429': {$ref: '#/components/responses/Retryable'}
        '431': {$ref: '#/components/responses/Problem'}   # header-too-large
        '503': {$ref: '#/components/responses/Retryable'} # exchange-unavailable, Retry-After 15: a device or pusher not confirmed gone; the watermarks hold; one retry with a fresh ID token, then Matrix logout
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
            - https://kodera.io/problems/header-too-large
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
      description: >-
        Retry no sooner than Retry-After seconds, with a fresh ID token: 30 for account-not-ready (the
        sign-out margin when the ID token predates this device's sign-out), 15 for every
        exchange-unavailable, and the limit's own wait for rate-limited. The client's back-off and
        fallback are in the record's "Availability and fallback".
      headers:
        X-Request-Id: {$ref: '#/components/headers/XRequestId'}
        Retry-After: {required: true, schema: {type: integer, minimum: 1}}
      content:
        application/problem+json:
          schema: {$ref: '#/components/schemas/Problem'}
```

**What each answer means to the client, and to the member:**

| Answer | Retry, or fall back | Client state | What the member sees |
|---|---|---|---|
| `200` | — | session stored in the issuer's vault entry, under this homeserver | the workspace, synced |
| `409` `account-not-ready` | **retry once** after `Retry-After` (30, or the sign-out margin); a second `409` **falls back** | nothing wiped; the exchange is tried again at the next app start | while retrying, nothing; after the fallback, "Open messages" where it works, otherwise "Messages are not available yet" with Retry |
| `503` `exchange-unavailable`, `502`, `504` | **retry** with the back-off (15, 30, 60 s, with jitter); a fourth consecutive one **falls back** | nothing wiped | while retrying, nothing; after the fallback, as for `409` |
| `429` | **retry** after `Retry-After`; never falls back | nothing wiped | nothing, unless the wait is long: "Try again in a moment" |
| `401` | one retry with a fresh ID token; then the realm grant is refreshed, or the member signs in to the realm again; never falls back | nothing wiped | the ordinary realm sign-in, only if the realm grant is gone |
| `403` `access-ended` | neither: terminal for this homeserver | wipe this homeserver's Matrix sessions and pushers only | "You no longer have access to this workspace" |
| no URL, `3xx`, `404`, `405` | **falls back** at once | nothing wiped | as for `409` after the fallback |

## Options considered

| Option | Why not chosen |
|---|---|
| **Exchange service on the tenant VM, Synapse `jwt_config`, the realm ID token, the agent deciding eligibility** (chosen) | Synapse runs unmodified with an upstream-maintained login type. The signing key stays on the VM, with the agent (ADR-0003). The credential that reaches the VM is useless at Core. Eligibility, the account and the signature come from the agent, which already manages them. Costs: one small process per tenant and a two-operation local socket on the agent. |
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
| A removed member, or one whose sessions outlive removal | Eligibility is `active_subjects`. Removal deactivates `user_id(sub)`, the only account the exchange opens; the deactivation re-sweep removes a device a login in flight created. `admit` answers `unavailable` once the agent's member set is more than 10 minutes old. | The agent's poll interval, as for every engine (ADR-0016), plus at most 170 s and one pass for a login in flight. |
| A stolen ID token | Single-use `jti` at the agent, durable; `iat` at most 300 s old; rate limits; the staleness sweep. | A thief who uses it first, within 300 s, gets a session on a device of their choosing that the member's own sign-out does not reach, for at most 24 hours plus one pass after that `admit`; it cannot be renewed without a fresh ID token. Standard rooms are not encrypted (the policy module refuses `m.room.encryption` there), so it reads every standard channel the member can. In confidential rooms it sees, for the same bound, the room state the policy module leaves readable (members, name, topic and the other metadata state of [ADR-0026](0026-immutable-confidential-room-boundaries.md)), senders and timing. Their timeline payloads are ciphertext only: keys are delivered through MLS over Core's relay, and registering a device, claiming a KeyPackage, receiving a Welcome, and publishing cross-signing bundles or key backups are Core operations that need a Core access token and the device's proof of possession, which a Matrix session is not. It can post ciphertext-shaped events there, which conforming clients refuse because MLS and Megolm authenticate the sender. Synapse's own key endpoints stay writable by any Matrix session, as today; the confidential-room design reads none of them. This holds while no confidential key is distributed through Synapse device keys or to-device messages. The [relay specification](../specs/CONFIDENTIAL_ENVELOPE_RELAY.md) plans Megolm session-key distribution through a Matrix/Olm implementation; a change that does so revisits this row and IC-17 before it is enabled. DPoP is a follow-up. |
| A sign-out racing an exchange | The per-device lock in the service, and the agent's watermark against ID tokens issued before the sign-out. | An unknown login outcome can leave an inert device whose tokens nobody received, until the staleness sweep. A deletion that completes after a later sign-in ends that sign-in; the client recovers by re-exchange (acceptance criteria). |
| A realm-level revocation (logout elsewhere, lost phone, revoked grant) while the membership holds | No new `admit` without a fresh ID token; the staleness sweep. | The exchanged session lasts up to 24 hours plus one pass after its last `admit`; accepted by the security seat with this record. |
| A sign-out that leaves a session behind | The sign-out rule: each stored session ended by the route that owns it; `/sign-out` answers `204` only once its devices and their pushers are confirmed gone; a sealed sign-out intent until each call succeeds. | A device that never comes back online: its exchanged sessions end with the staleness sweep; a fallback SSO session stays until it is used again or the membership ends. |
| Replay of the login assertion | 30 s plus 120 s leeway, internal network only, never returned or logged. | A process already on the VM, which can read Synapse's secrets anyway. |
| Signing-key disclosure | Held by the agent only, readable by its process alone; never backed up; Synapse holds the public half. Rotation rewrites `jwt_config` and restarts Synapse, then the agent reloads the key; no overlap needed. | Logins on that one homeserver, which the agent's administrator token already allows. |
| A compromised `matrix-session` (it parses attacker-supplied tokens) | It holds no key and no administrator token. It can obtain an assertion only through `admit`, which signs only for an active member's own bound, UUID-shaped account, never `kodera-agent` or `kodera-rooms`, and records every device it admits for the sweeps. | Sessions for any active member of that one homeserver. The service, not the agent, names the `device_id` at login, and Synapse does not consume the assertion's `jti`, so such a session can sit on a device the ledger does not hold: it is not swept, and ends with the membership or the operator's response (rotate the key, delete the devices of the managed accounts). Never an administrator, room-access or inactive account (IC-12). |
| A chosen `device_id` | Derived by the service from `(server_name, issuer, sub, installation, role)`. | — |
| Login floods and lock-outs | Per-address and per-subject limits inside Synapse's account bucket; the client address taken only from the header the edge overwrites, then forwarded; Synapse's `429` passed on. | A shared office address at the start of the day: sizing is an acceptance criterion. |
| Secrets in logs | The logging rule; a test captures every log line and asserts that no token, assertion or `installation_id` appears. | — |
| Use from a browser | No CORS header; `no-store`. | — |
| The local socket used by another process | A dedicated volume; the peer's user ID checked; two operations; unreachable from the edge. | — |
| A session copied to another phone through a device backup | Session, `installation_id` and encryption store stored this-device-only on every platform (acceptance criteria). | — |

**Multiple realms per workspace.** A homeserver admits exactly one issuer; a configuration with zero or several stops the process. The staff realm is never admitted. Partner members (ADR-0025) and single-channel guests from another realm keep the interactive path.

## Consequences

### Native clients

- **Vault: one entry per issuer, Matrix sessions keyed inside it** by `(server_name, user_id)`: the `app` session and its pusher IDs, and, with B2, on iOS the `notifications` session in the extension's keychain access group. Each session is sealed with additional authenticated data binding the issuer, the server name and the user ID. The current `KDV1` codec binds `(organisationId, deviceId)` and refuses a non-UUID, so this needs a new codec version, migrated once on first open. Switching workspace no longer wipes the vault.
- **This-device-only storage.** The `installation_id`, the encryption store (the device's encryption identity and keys), every Matrix session and the sealed sign-out intent are stored so that no backup or device transfer carries them: otherwise two phones would share one `device_id`. The `installation_id` and the encryption store are kept or discarded together (IC-17).
- **Background re-exchange and sign-out.** The app schedules the 20-hour re-exchange as platform background work and follows the sign-out rule, including its sealed intent, on every platform.
- **The authentication layer returns the ID token.** Today `AppAuthBackend` on iOS and on Android discards the ID token of a fresh-token action. It must return the ID token of a forced refresh, one per exchange or sign-out; the desktop host's OIDC client likewise.
- **At app start,** after restoring each realm grant, the client exchanges or refreshes for the active workspace's homeserver first and for the others lazily, giving workspace-wide sync before any room opens.
- **iOS:** the exchange replaces `MatrixSsoAuthorizerBackend` where Core advertises it, which removes the sheet behind SI-03. **Android:** it replaces the Matrix SSO path and its refused callback. **Desktop:** the Rust host performs the exchange over IPC and keeps the sessions in its keychain backend. **Web:** unchanged.

### Server and other contracts

- **Core:** the `Tenant` field, the per-tenant flag with its eligibility checks and constraint, and **a member set recorded on a first owner's claim and when the flag is turned on**, through the existing emitter. Invited joins already record one; a first owner's claim does not, and while the organisation's head revision is 0 the agent receives no set, so a single-owner dedicated-realm workspace would answer `not-ready` forever. Core advertises no URL for a tenant whose organisation has no recorded member set. This is a prerequisite for turning the flag on.
- **The tenant agent:** the local socket, its two operations, the signing key and its signing rule, the `jti` ledger, the watermarks, the exchanged-device ledger and its two sweeps. These are Agent API changes.
- **Room-access and LiveKit:** no change. Room-access calls `whoami` with the member's Matrix token, and the stable `device_id` keeps the LiveKit identity stable.
- **Push (B2):** the `app` session registers the pusher on each homeserver, once B2 provides a pushkey. The client re-sets it, idempotently, after every re-exchange of a session that carries one, before it reports that session ready; a session with no applicable pusher (a B1 build without a pushkey, the iOS `notifications` session) reports ready without registering one; sign-out, deactivation and the staleness sweep remove it with the device. The `notifications` device has no pusher. **Cost of the 24-hour bound:** where the platform does not run the app's background re-exchange for more than 24 hours, the device and its pusher are swept, and pushes from that homeserver pause until the app is next opened.
- **Deployment:** the service in the tenant profile of Kodera-operated homeservers; the edge route on the Matrix client-API origin, present only with the flag; `jwt_config` behind the flag, with its mutation tests; a key-pair step in provisioning and rotation. No realm change. The Community stack is unchanged.
- **Easier:** everything on the mobile V1 critical path that needs a Matrix token at start. **Harder:** one more process per tenant, and an agent that answers a local socket.

## Rollout

1. **This record accepted** by the API and security seats, with Fleet's confirmation. Done on 2026-12-10.
2. **Core** (the `Tenant` field, the flag and its constraint, the member set on a first owner's claim and on flag enablement), **the agent socket, the service, the generator and the edge** land with the flag off, with the tests below green in CI.
3. **Lab:** the flag on; native debug builds exchange against it.
4. **Staging cell first:** one dedicated-realm staging tenant on `staging.kodera.io` with the flag on. Observed there: success rate, p95 latency, counts of `409`, `429` and `503`, every revocation row exercised by hand including a sign-out during an exchange, a sign-out in the fallback state and after a flag rollback, the staleness sweep removing a device left unused for 24 hours, the rate at which background re-exchange runs on each platform, and a build upgraded over an existing grant exchanging without a new sign-in.
5. **Production,** tenant by tenant, eligible tenants only. Turning a tenant's flag off removes the URL from Core at once.
6. **Native SSO code** stays until the follow-up record covers the out-of-scope cases.

## Test plan

Each test must be able to fail; each refusal has a mutation that proves it.

- **Service, with fakes for Synapse, the issuer and the agent:**
  - every `401` reason gives the same answer: wrong `iss`, `aud` or `azp`; a missing `azp`; payload `typ` `Bearer`, `Refresh`, `Logout` or absent; a JOSE `typ` other than `JWT`; an `events` claim; expired; `iat` too old or in the future; `exp − iat` too long; `alg: none`; `HS256` with the public key; an unknown `kid`; a forbidden header; a replayed `jti`;
  - a real Keycloak logout token and a real refresh token, each refused;
  - `409` (including an ID token issued before the device's sign-out, with its `Retry-After`), `403` and `503` mapped from the agent's outcomes, with `request_id` and `X-Request-Id`; a plain `not-ready` with `Retry-After: 30`, every `503` cause on both routes with `Retry-After: 15`, and no `409`, `429` or `503` without `Retry-After`;
  - the `signed-out` `Retry-After` with the realm's clock 0, 10 and 30 s behind the VM's: the fresh ID token fetched after the wait is admitted;
  - `/sign-out` answers `204` only on `done`, and `503` when the agent reports a device or pusher not confirmed gone;
  - the service process can read no signing key and no administrator token;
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
  - `sign_out` deletes both devices, succeeds on a missing account, answers `done` only once devices and pushers are confirmed absent, and keeps the watermark when Synapse fails;
  - the signing rule: no assertion through the socket for `kodera-agent`, `kodera-rooms`, a localpart that is not a canonical lowercase UUID, a localpart other than the lowercased `sub`, or any outcome but `ready`;
  - a Synapse lookup that fails → `unavailable`; a member set whose last successful pull is older than 10 minutes → `unavailable`;
  - the staleness sweep: a device whose last `admit` is 24 hours old is deleted with its pusher, flag on and off; one re-admitted at 23 hours is kept; an `admit` arriving during its deletion waits and its login survives; after a ledger loss every `KDR…` device is deleted before the next `ready`;
  - the deactivation re-sweep: an account deactivated, then a device registered on it, is swept again at least 170 s later although it is already deactivated;
  - the peer-credential check on the socket.
- **Core:**
  - `verify_access_token` refuses an ID token;
  - the flag refused for a shared-realm organisation, the default community and a second tenant of the same realm, including two concurrent requests;
  - `matrix_session_exchange_url` is `null` unless the flag is on and eligible, and `null` while the organisation has no recorded member set;
  - a first owner's claim on a dedicated-realm organisation records a member set that lists the owner active, and so does turning the flag on; a single-owner workspace reaches `ready` with no second member.
- **Generator:** `jwt_config` only with the flag; ES256 and a public key only, in the form the real-Synapse test confirmed (a file, otherwise inline); in both forms the self-test refuses anything but exactly one SubjectPublicKeyInfo P-256 `PUBLIC KEY` PEM block (a second block, a private key, a certificate, another curve); the key file public-only, and no Synapse mount of the agent's key directory; `issuer` and `audiences` set; a non-Kodera issuer refused; the route only with the flag; each refusal with its mutation.
- **Real Synapse at the pinned version:**
  - the JWT login works with refresh tokens, onto an existing account and a given `device_id`;
  - it refuses a wrong `iss` or `aud`, an assertion just past 150 s and a deactivated account, and accepts one just inside 150 s;
  - an exchanged member can still sign in by SSO on the web to the same account;
  - `GET /_synapse/admin/v1/auth_providers/{provider}/users/{sub}` returns the binding the agent's `create_account` wrote;
  - the administrator device deletion ends the device's tokens and removes its pusher; deactivation does the same for every device;
  - deactivation deletes devices before it sets the deactivated flag, and a login is refused once the flag is set; a JWT login overlapping a deactivation leaves no access or refresh token alive after the re-sweep;
  - `X-Forwarded-For` reaches the per-address limit;
  - one installation re-exchanged at 20 hours keeps one device; after the device is swept and confirmed absent, a re-exchange returns the same `device_id` (IC-17).
- **Real Keycloak at the pinned version:** a refresh returns an ID token, for an online and an offline grant, with payload `typ` `ID`, a `jti` and an `azp`; a logout token carries payload `typ` `Logout`.
- **Room-access:** a token minted for an exchanged session, and the guard removing it after deactivation.
- **iOS, Android and desktop:**
  - first launch to a synced workspace with no browser sheet;
  - SI-03's regression: the scene going inactive during the exchange cancels nothing;
  - no request at all to any exchange URL when Core advertises none, or one outside `server_name`, or one that redirects;
  - an advertised endpoint answering `404`, `405` or a persistent `502` leads to the fallback rule;
  - a refused Matrix refresh leads to a silent re-exchange with a fresh ID token;
  - `409` keeps everything; `403` ends that homeserver only;
  - sign-out of one workspace leaves the others; sign-out without a realm grant logs the iOS app's device out (both iOS devices, with B2);
  - sign-out in the fallback state (an SSO session) and after a flag rollback (an exchanged session, no URL): afterwards Synapse holds no device and no pusher of this installation;
  - sign-out while offline keeps a sealed intent and completes it at the next start; a pending intent is never dropped, and a new sign-in starts no exchange until every pending intent of that issuer is done (the same account, a second subject sharing the installation, a rotated `installation_id`);
  - a swept device's refused token leads to a silent re-exchange and, for a session that carries one, a re-set pusher; the 20-hour re-exchange runs from background work;
  - on iOS before B2, no `notifications` exchange is ever requested; with B2, the extension and the app refresh their own sessions with no lost refresh token.
- **Staging:** each revocation row, by hand.

## Implementation acceptance criteria

The implementation lanes meet each criterion with its tests at the gate the [B1 implementation plan](../../../../docs/mobile/b1-implementation-plan.md)'s IC table assigns to each proof: B1 staging, before the flag is turned on anywhere outside the lab, for most; B2's gate for the iOS notification extension's proofs (IC-9, IC-10); and the native confidential gate, before confidential rooms are enabled on a native client, for the encryption-store and confidential crypto proofs (IC-9, IC-17). IC-1 to IC-16 come from the security review of this record, IC-17 from its acceptance; none changes the decision.

1. **A late sign-out never outlives a later sign-in (IC-1).** Each administrator call in `sign_out` has a 10 s timeout and the operation answers within 20 s, under the 30 s watermark margin. These bounds still protect a session against a sign-out started by another client. The client itself never starts a new exchange while a sign-out intent of that issuer is pending (the sign-out rule, IC-16). Test: a device deletion that completes after a new sign-in ends with a recovered session after one silent re-exchange, and a re-set pusher where the session carries one.
2. **No replay across a tenant handoff (IC-2).** Core refuses the flag on a realm while a previous exchange-enabled tenant of it is not confirmed stopped. A tenant is confirmed stopped when Core received its first not-serving report, after the flag went off, at least 15 minutes ago: longer than any admissible ID token (300 s plus 30 s of skew) and its `jti` retention. Its latest report must also be not-serving and at most 5 minutes old, with no serving report since that first one. Ages are measured on Core's clock at receipt. For a VM that is gone, an audited operator override stands in for the reports; the floor then runs from the later of the flag going off and the override. The rule covers the realm's deleted tenants. Test, with T the time Core received the first not-serving report: the flag refused at T plus 14 minutes and accepted at T plus 15 with a not-serving report under 5 minutes old; refused with no not-serving report, with a latest report over 5 minutes old, and after a later serving report; with the override, refused 14 minutes after the later of its two times and accepted at 15.
3. **The contract matches the route (IC-3).** The contract file under `packages/api-contract/` uses the client-API origin as its server and the full paths, as the fragment above does. A contract test posts to the exact URL Core advertises and to that URL followed by `/sign-out`, and receives no redirect.
4. **Every eligible workspace has a member set (IC-4).** Core records a member set on a first owner's claim and when the flag is turned on, and advertises no URL for a tenant whose organisation has none. Test: a single-owner dedicated-realm workspace, claimed and never joined, reaches `ready`.
5. **A stolen ID token gives bounded access (IC-5).** Test: a session opened with a victim's ID token on an attacker-chosen `installation_id` is deleted, with its pusher, within 24 hours plus one pass of its `admit` while the membership holds; the member's own sign-out does not reach it, as stated in the security analysis.
6. **No admission on a stale member set (IC-6).** `admit` answers `unavailable` when the agent's last successful pull from Core is older than 10 minutes. Tests: Core unreachable, the agent's credential revoked, and egress blocked each lead to `503` within 10 minutes. The implementation records whether the realm also disables a user whose membership ends.
7. **The client address cannot be chosen by the client (IC-7).** The service takes the address only from the `X-Forwarded-For` the edge overwrites. Tests: a client-supplied `X-Forwarded-For` changes neither the service's per-address count nor Synapse's. The per-address limit before verification admits at least 40 requests from one address in one minute (twenty iOS devices of one office starting together, one exchange each in B1 and two with B2); a test from one address with forty subjects meets no `429` from the service.
8. **Issuer keys are discovered safely (IC-8).** The JWKS comes from the pinned issuer's metadata and is cached for 10 minutes. An unknown `kid` causes at most one refetch per issuer per 60 s, single-flight, and is `401` if still unknown. Only keys whose `use` is `sig` or absent are used, with `kty` and `crv` bound to `alg` (RSA of at least 2048 bits for `RS256`, P-256 for `ES256`); the realm's encryption key is never used. Cached keys serve for up to 24 hours while the issuer is unreachable, then the answer is `503`. Tests: a flood of unknown `kid` values causes at most one outbound fetch a minute; an encryption key and a mismatched `kty` are refused.
9. **Nothing is restored onto a second phone (IC-9).** The `installation_id`, the encryption store, every Matrix session and the sealed sign-out intent are this-device-only: on iOS, keychain items with an accessibility class ending in `ThisDeviceOnly` (after first unlock, for the extension); on Android, storage excluded from Auto Backup and device transfer, with keys in the Android Keystore; on desktop, local keychain items that do not synchronise. Tests: the platform's backup rules exclude each item, and a restored backup holds no session, no encryption store and no `installation_id`.
10. **Sign-out completes even offline (IC-10).** The sealed sign-out intent of the sign-out rule, never dropped, and completed before any new exchange for that issuer. Tests: a sign-out with the network off shows the workspace signed out at once, and at the next start with a network Synapse holds no device and no pusher of this installation; a new sign-in made while still offline starts no exchange and shows that sign-out is finishing, and on reconnect the intent completes before the exchange.
11. **The edge logs no credential (IC-11).** The edge's access log redacts `Authorization` on both paths, with or without the route, so a request that arrives after the route is removed is redacted too; the log-leak test captures the edge's log as well as the service's and the agent's.
12. **The socket touches only exchanged devices of a member's own account (IC-12).** Both socket operations refuse a `device_id` that does not match `^KDR[A-Z2-7]{26}$`, and `sign_out` resolves the account and applies the localpart rule exactly as `admit` does. Test: no device of `kodera-agent`, `kodera-rooms`, or a non-`KDR` device, can be recorded or deleted through the socket.
13. **A failing sweep stops new admissions (IC-13).** While any sweep deletion fails or cannot be confirmed, `admit` answers `unavailable`, the agent reports the failure to Core within one pass and retries on every pass. Test: the administrator API refused through the 24-hour deadline with the existing chain kept refreshing: no `ready` is answered, the failure is reported, and the device is deleted on the first pass after recovery.
14. **The deactivation re-sweep survives a lost answer (IC-14).** Real-Synapse test, pinning the order inside deactivation: Synapse commits the deactivation and the agent is killed before the answer arrives; after the restart the re-sweep runs, and no token of the account is alive 170 s plus one pass later; a device registered after the re-sweep is deleted by the staleness sweep.
15. **A fallback sign-out completes past the refresh lapse (IC-15, extends IC-10).** Real-Synapse test, pinning that logout accepts a known expired access token and removes the pushers of its device: `/logout` with an access token expired past its refresh token's lapse answers `200` and leaves no device and no pusher. Client test: a sign-out made offline and replayed 25 hours later leaves no device and no pusher of this installation. If the real-Synapse test fails at the pinned version, the pusher is ended by the push gateway rejecting its pushkey (B2).
16. **A replayed sign-out never undoes a later sign-in (IC-16).** A pending intent is never dropped: the client completes every pending intent of an issuer before any new exchange for it, so no replay can follow a later sign-in, and each intent touches only the devices or tokens it names. The sealed intent stores its `issuer`, `subject` and `homeserver` alongside its call inputs (`installation_id` and the session's Matrix access token(s) for step-2 fallback), so replay never infers binding fields from the current vault entry and stays live after another subject replaces the realm grant. The old credentials are revoked (`/sign-out` `204`, or `/logout`) before the replacement session exists. Client tests: (a) the same account on the same installation: the intent completes, then the new exchange runs, and the old refresh token is refused afterwards; (b) two subjects of one issuer sharing an installation, and homeserver binding: before Bob's exchange, Alice's device is gone (falling back to step 2 with Alice's sealed session token when Bob's realm sign-in replaced Alice's grant) and her old refresh token is refused; a `204` from a `/sign-out` sent with Bob's grant leaves Alice's intent pending; an intent sealed for homeserver A never sends credentials to homeserver B, and even a mismatched `204` returned for homeserver B (no such device there) leaves the intent pending; Bob's session, created after, survives; (c) a rotated `installation_id`: A's intent completes and A is gone, and B, created after, survives; (d) offline: no exchange starts, the notice shows, and on reconnect the order holds. The client sets the pusher of a session that carries one again at every start. Real-Synapse test, flag off, with the old call completing last, pinning that the old device's logout reaches no pusher of the new session although both share one pushkey: the new session's device and pusher are present afterwards.
17. **An installation's device never changes encryption identity (IC-17).** Native clients encrypt end to end in v1, in confidential rooms, and a peer that knew a device holds it to the encryption identity the project's native crypto binds to its `device_id`. Every re-exchange of an installation's session derives the same `device_id`, from the same inputs; so a `device_id` must never reappear with another encryption identity. Two cases, in this order, with the same derivation inputs:
    - **(a) Re-exchange on a live chain.** The re-exchange at 20 hours, while the session's refresh chain is live, keeps the one Synapse device and its encryption identity. It never creates a second device for the same installation and role, and the LiveKit identity does not change.
    - **(b) Return after the sweep.** Once the staleness sweep has deleted the device, a re-exchange returns the same `device_id` on a new Synapse device. The client keeps the same encryption identity, from its this-device-only encryption store. A client without that store (lost, or wiped) creates a new `installation_id`, and so a new `device_id`, before it exchanges.

    The pusher is not part of the server-side assertion. A session that carries a pusher (the `app` session, once B2 provides a pushkey) has it set again after every re-exchange, before the client reports it ready; a session with no applicable pusher (a B1 build without a pushkey, the iOS `notifications` session) reports ready without registering one (open question 2). This criterion assumes the confidential key path of today (security analysis, "A stolen ID token"); a change that distributes keys through Synapse revisits it. IC-16's independent logout test stands. Tests: real-Synapse (Synapse's device semantics): (a) two exchanges of one installation, the second at 20 hours on the live chain, return the same `device_id` and Synapse lists one device for it; the run records whether the first session's tokens still work. (b) The disposable device first uploads device keys and one-time keys, and the test reads back the device keys from Synapse and verifies a positive unclaimed one-time-key count just before the deletion without claiming a key (via `one_time_key_counts` from an empty `POST /_matrix/client/v3/keys/upload` or `device_one_time_keys_count` from `/sync`, never `/keys/claim`); then the device is deleted as the staleness sweep deletes it, and confirmed absent: Synapse holds no device, access or refresh token, device key or one-time key (which the confidential design does not read), to-device message or pusher for that `device_id`. A re-exchange then returns the same `device_id`, and a peer that synced the device before the sweep still delivers a to-device message to it under that `device_id`. Client tests, at B1: the vault keeps the `installation_id` across re-exchange; a pusher-bearing `app` session has its pusher set again before it is reported ready; a session with no applicable pusher is reported ready without registration. The encryption-store tests (the identity kept after a sweep; a new `installation_id` without the store; a sign-out that wipes the store retires the `installation_id`) and the crypto side (a peer that knew the device still exchanging confidential messages with it after the sweep) run where the native encryption store is created, in the native confidential-messaging interop tests, before confidential rooms are enabled on a native client.

## Open questions

Each has the test that decides it; the design is safe under either answer.

1. **Is the pinned Synapse image built with the JWT login's optional dependency, and does it accept the `jwt_config` public key as a file?** Decided by the real-Synapse test. If the dependency is missing, the image gains it before the flag can be turned on. If the file form is refused, the generator gives the key inline, under the same one-block self-test (Acceptance).
2. **Does a JWT login onto an existing `device_id` keep that device's pushers?** Either way the client re-sets the pusher of a session that carries one after every re-exchange, before it reports the session ready (IC-17).
3. **Is a new member always in a channel at first launch,** so that the agent has made their account? If the first-launch `409` rate measured on staging is high, the follow-up record on account creation is brought forward.
4. **How often do the platforms run the background re-exchange?** Measured on staging. Security holds either way, since the sweep is enforced by the agent; if a dormant device loses its pusher too often, the bound is revisited by the security seat, never removed.
