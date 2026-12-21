# B1 implementation plan: Matrix session exchange (SRV-ADR-0027)

Status: Proposed. This plan splits [SRV-ADR-0027](../../apps/server/docs/adr/0027-matrix-session-exchange-for-native-clients.md) into slices. Nothing it describes is implemented. SRV-ADR-0027 was accepted on 2026-12-10 (its Rollout step 1), with the deviations and rulings of §5. The repository's issues and GitHub Project hold the roadmap.

Every slice:

- changes about 800 lines or fewer, tests included, and states its own budget;
- can merge on its own, with every CI gate it touches green;
- states its **flag state**, one of three:
  - **dark**: no deployed process and no client reaches anything it adds until the enablement slices (E1, FL4, FL5) run;
  - **live, inert**: it runs in production with the flag off, but changes no member-visible behaviour (for example a sweep that finds nothing to delete);
  - **live**: it changes deployed behaviour with the flag off. Such a slice says what changes.

Part of the work lives in Fleet, the private operations repository that runs Kodera-operated tenant VMs. This plan describes Fleet work only by interface and contract: what the tenant VM must provide, the IC-n it serves, its dependencies, its flag state and its reviews. Fleet tracks its own implementation detail privately.

## 1. Component map

### In this repository

| ADR element | Path | Exists today | Owner |
|---|---|---|---|
| `matrix-session` service (`POST /_kodera/matrix/session`, `…/sign-out`) | new package `apps/server/matrix_session/` (a sibling of `apps/server/room_access/`), shipped in Core's image (`apps/server/Dockerfile`, one `COPY` line) | No | API seat |
| Image build allowlist | `apps/server/.dockerignore` excludes everything (`**`) and allowlists each runtime module by name; `apps/server/tests/test_development_boundary.py` (`assert_image_boundary`, `test_image_build_context_is_allowlisted`) holds the exact list. Every slice that adds a module the image must carry edits **both** files | Yes | API seat |
| Shared HTTP primitives (limiter, bounded server, bounded body read, client-address key) | today private to `apps/server/room_access/server.py`: `GrantLimiter` (`:68`), `_BoundedHeaderStream` (`:130`), `_client_ip_key` (`:182`), `_BoundedServer` (`:211`), `_read` (`:264`), and the `Retry-After` and `429` handling (`:349-420`, `:468-509`). Slice M0 extracts them into a new shared package | Yes, private to room-access | API seat |
| ID token parsing helpers | `apps/server/services/identity/access_tokens.py`: JOSE parsing (`_object`, `_segment`, `_unique`, private today), refusal of forbidden headers, `IssuerKeySnapshot` key handling. The module imports only the standard library, PyJWT and cryptography. `services/identity/trusted_issuers.py` parses static trust snapshots only: **JWKS discovery and caching are new** (M1) | Partly | API seat |
| Tenant agent: the local socket, `admit` and `sign_out` | `apps/server/tenant_agent/`: new `exchange.py` and `exchange_socket.py`; the thread is started in `__main__.py`, next to the webhook thread (`:260-267`) | No | API seat |
| Agent signing key and signing rule | new `tenant_agent/assertion.py`. It loads the key from a configured path; the key itself is generated on the VM (FL2) | No | API seat |
| Agent durable state (`jti` ledger, watermarks, exchanged-device ledger bound to the VM's ledger marker and the key's fingerprint, pending re-sweeps, time of the last successful pull) | `tenant_agent/state.py`, following the existing `_write` atomic-rename pattern (`:21-27`) and the `member_gate` lock order (`:48-50`) | No | API seat |
| Account resolution | `tenant_agent/synapse.py`: `user_id` (`:135`), `sso_provider` (`:392`) and `account` (`:406`) exist. New: the `auth_providers/{provider}/users/{sub}` lookup and the device and pusher admin calls | Partly | API seat |
| Sweeps (staleness, deactivation re-sweep, ledger-loss recovery) | `tenant_agent/__main__.py` `Periodic` (`:84-120`); `tenant_agent/synapse.py` `converge` (`:449-487`) gains the pending re-sweep record | No | API seat |
| Agent → Core exchange status (IC-13 failure report; the "confirmed stopped" signal for IC-2) | `agent-api.openapi.yaml` (0.13.0) in **three** byte-identical copies: `packages/api-contract/`, `apps/server/contracts/`, `apps/web/contracts/` (`check-contract-parity.sh`; `ci-server.yml`, `ci-web.yml`, `security-sbom.yml`). The Agent API views live in `apps/engine_intents/api/`. `tenant_agent/core_api.py` today only pulls, acks and reports results | No | API seat |
| Core per-tenant flag, its eligibility rules and constraint, the client-API host, the advertised URL | `apps/tenancy/models.py` (`Tenant`, `:67`; it holds `slug` and `realm`, no zone), a new migration, `Organisation.shared_realm` (`apps/orgs/models.py:66`). The Matrix domain is the setting `KODERA_MATRIX_DOMAIN_SUFFIX`, read from the environment by `config/settings/deploy.py` and `customer_http.py`; the operator profiles (`job_queue.py` through `base.py`, `deploy_operator.py`) keep the base default today | No | API seat |
| `Tenant` serialisation for `getTenant` and `listTenants` | `apps/billing/tenant_reads.py` (`_tenant`, `:63`) | Yes | API seat |
| Database role of Core's HTTP process | `apps/server/core/db/api_writer_role.py` grants column-scoped `UPDATE` (`UPDATE_COLUMNS`; on `tenancy_tenant` only `status`, `status_changed_at`, `updated_at`), applied by migrations and held by `tests/test_engine_intents_writer_role.py` | Yes | API seat |
| Operator entry point for the flag and the host | a new management command guarded by `require_operator_profile()` (`apps/orgs/management/operator.py`) | No | API seat |
| Member set on a first owner's claim and on flag enablement (IC-4) | `apps/engine_intents/services.py` (`emit_member_set` `:301`, `_ensure_latest` `:786`), `apps/orgs/claim_consumption.py`, `apps/orgs/member_set_hooks.py`. `consumeOwnerClaim` runs under a column-scoped role with an exact insert inventory (`dev/accept_owner_claim_consume_http.py`, five inserts; `tests/test_owner_claim_consume_fixture.py`) | No (invited joins do record one) | API seat |
| Core refuses an ID token | `services/identity/access_tokens.py`, `verify_access_token` (`:405`). It already requires `typ` and `aud`; only a negative test is missing | Behaviour exists | API seat |
| Core contract fields `Tenant.matrix_session_exchange` (desired state, read by Fleet) and `Tenant.matrix_session_exchange_url` (the only field clients act on) | `core-api.openapi.yaml` in three copies, plus the files every Core version bump touches: `packages/api-contract/package.json` and `README.md`, the root `package-lock.json`, `apps/server/contracts/README.md`, `apps/web/contracts/contract.lock.json`, `apps/web/src/api/schema.d.ts`, `apps/web/src/mocks/generated/examples.ts`, `apps/web/tests/unit/api/contract-consumer-alignment.test.ts`, `apps/web/src/mocks/contractVocabulary.test.ts`, `apps/web/src/features/docs/developerDocsContent.json` with the regenerated `apps/web/public/llms.txt` and `public/developer-docs/{en,fr}/api.md`, and the server version-pin tests (`test_e2ee_contract.py`, `test_proximity_contract.py`, `test_customer_read_contract.py`, `test_realm_discovery_contract.py`) | No | API seat |
| Exchange contract file and its problem types | new `matrix-session.openapi.yaml`. Contract lint (`redocly`) and `check_contract_change.py` read only `apps/server/contracts/*.openapi.yaml`. CONVENTIONS §6 is **Core's** registry: `tests/test_intake_contract.py` requires it to equal Core's `ProblemType` enum, and `tests/test_customer_read_contract.py` pins the whole file's hash (`N4_OLD_CONVENTIONS`) | No | API seat |
| Synapse configuration of the Community stack | `deploy/community/configure_synapse.py` (and its checked copy in `packages/create-kodera/assets/`). Out of scope in v1: it must gain **no** `jwt_config` (a negative case in the existing `deploy/community/test_bounded_sso.py`, slice M3) | n/a | — |
| Realm and native clients | `apps/server/worker/vendor/keycloak/org-realm-template.json`. **No change** (ADR "It needs no realm change") | n/a | — |
| Native vault codec | `KDV1` is specified by the vectors `packages/kodera-rs/vectors/mobile-ffi-v1.txt` and implemented three times, each tested against them: Rust (`packages/kodera-rs/src/mobile_ffi.rs`), Swift (`apps/ios/packages/KoderaDomain/Sources/KoderaDomain/KoderaMobileFfi.swift`) and Kotlin (`apps/android/domain/src/main/kotlin/io/kodera/android/domain/KoderaMobileFfi.kt`). **No mobile app links the Rust crate**; the desktop host does not use `KDV1` (`apps/desktop/src-tauri/src/keychain.rs` keeps per-account keychain slots) | Yes (v1) | Rust core, iOS, Android |
| Native: the auth layer returns the ID token | `apps/ios/packages/KoderaAuth/Sources/KoderaAuth/AppAuthBackend.swift`, `apps/android/app/src/main/kotlin/io/kodera/android/auth/AppAuthBackend.kt`, `apps/desktop/src-tauri/src/gui/desktop_oidc.rs` | No | Client seats |
| Native: session storage | iOS `KoderaAuth/KeychainSessionVault.swift`, `TokenStore.swift`; Android `client/RustSessionVault.kt`, `app/auth/SessionStorage.kt`, `res/xml/backup_rules.xml`, `res/xml/data_extraction_rules.xml`; desktop `src-tauri/src/keychain.rs` | Partly | Client seats |
| Native: reading `Tenant` from Core | No native client reads `getTenant` or `listTenants` today. iOS `KoderaClient/CoreWorkspaceClient.swift` and Android `client/CoreWorkspaceClient.kt` are where the read is added | No | Client seats |
| Native: exchange client, fallback, sign-out rule | iOS `KoderaAuth/MatrixSsoAuthorizerBackend.swift` (replaced where advertised), `KoderaAuth/Revocation.swift`, `KoderaClient/MatrixRoomClient.swift`, `App/AppSessionModel.swift`; Android `client/MatrixRoomClient.kt`, `app/session/SessionController.kt` | No | Client seats |
| Desktop: Matrix runs in `@kodera/web` inside the host's webview | `apps/web/src/auth/matrix.ts`, `apps/web/src/auth/desktopOidc.ts`, the host bridge `apps/desktop/src-tauri/src/gui/ipc_bridge.rs` (and `gui/tests/ipc_security.rs`), `src-tauri/src/workspace_session.rs`. The ADR puts the exchange in the Rust host, over IPC. The browser build of `@kodera/web` is unchanged | No | Desktop seat, web seat |
| Real Synapse and Keycloak harness | new `apps/server/dev/exchange_live/`, beside the other live harnesses of `apps/server/dev/`. Not under `apps/server/tests/`: `scripts/ci/select_pytest_shard.py` runs every `test_*.py` there in the unit shards, with PostgreSQL only | No | API seat |

### What the tenant VM must provide (Fleet)

| Interface | Contract the VM meets | Slice | Owner |
|---|---|---|---|
| The Matrix client-API origin on the edge | The edge serves `/_matrix/client/*` and `/_kodera/rooms/token` on the tenant's homeserver client-API origin. The exchange routes sit on that origin | Interface required by FL3 | Fleet |
| The `matrix-session` process | Runs from Core's image, pinned by digest, only while the flag is on. Holds no signing key and no administrator token. Listens on the VM's internal network only | FL1 | Fleet |
| Synapse `jwt_config` | Present only while the flag is on **and** the agent's public key has been read back from that VM. ES256 with that key, as a file when I1 confirms the pinned Synapse accepts one, otherwise inline; in both forms exactly one SubjectPublicKeyInfo P-256 `PUBLIC KEY` PEM block (decision 6). `subject_claim: sub`, `issuer: kodera-matrix-session`, `audiences: ["synapse:{server_name}"]` | FL1 | Fleet |
| The local socket | A directory shared only by the agent and `matrix-session`, never backed up and unreachable from the edge. The process identity of `matrix-session` is one no other process on the VM shares, so the agent's `SO_PEERCRED` check tells them apart (open decision 5) | FL1, FL2 | Fleet |
| The agent's signing key | One ES256 (P-256) key pair, generated on the VM while the flag is on, private half readable only by the agent's process, never leaving the VM, never backed up | FL2 | Fleet |
| The agent's socket configuration | Delivered to the agent only while the flag is on; removing it stops the socket | FL2 | Fleet |
| The ledger marker | A random value on the VM, present whether the flag is on or off, kept out of every backup and snapshot, and rewritten by every restore, clone or move of the VM. The agent binds its exchanged-device ledger to it (A1, A3) | FL2 | Fleet |
| The edge routes and log | `POST /_kodera/matrix/session` and `POST /_kodera/matrix/session/sign-out`, exact paths, only while the flag is on. `X-Forwarded-For` overwritten with the accepted peer address. No `Authorization` and no body in the access log for these two paths, with or without the route. No CORS headers | FL3 | Fleet |
| Flag delivery | Core's per-tenant flag, read from `Tenant.matrix_session_exchange` (C4), reaches the VM and switches FL1, FL2's socket configuration and FL3 on or off together, in a fixed order: on enable the socket configuration comes last, on disable it goes first. Only to a VM whose running images are at or above the release floor (§3). First for the lab only (FL4), then outside it (FL5) | FL4, FL5 | Fleet |
| Synapse pin parity | The Synapse image I1 tests is the one operated homeservers run | Fleet-side check (decision 9) | Fleet |

## 2. Slices

Notation: **IC-n** is the ADR's implementation acceptance criterion n. Every slice gets **three independent reviews** at the exact head it merges. **Audit** is an additional security audit. It is required for every slice that touches the signing key, the admit path, the revocation sweeps, Synapse's login trust (`jwt_config`), a credential at rest or in transit (ID tokens, Matrix sessions, the `installation_id`, sign-out intents, bearer redaction), or the member-set path that drives deactivation. "Recommended" marks a slice where the audit is advised but not required. Tests run locally, with evidence attached to the pull request, unless CI already runs them.

Every test key is generated at test time. No private key is committed anywhere, including fixtures.

### Track K: contracts

**K1. Exchange contract file.** About 450 lines.
- Scope:
  - `matrix-session.openapi.yaml`, copied from the ADR fragment, with the client-API origin as its server and the full paths. Canonical in `packages/api-contract/`, with a byte-identical copy in `apps/server/contracts/` so the contract lint and `check_contract_change.py` cover it.
  - `check-contract-parity.sh` learns per-contract copy lists, so this file is compared with `apps/server/contracts/` only (the web client never reads it). Its self-test gains the case.
  - The four problem types (`account-not-ready`, `access-ended`, `exchange-unavailable`, `header-too-large`) go in **their own registry section** of CONVENTIONS, beside the Agent API's (§14), not in §6. §6 is Core's registry and must equal Core's `ProblemType` enum. This deviates from the ADR's wording ("added to §6"); it is listed in §5 for the ADR's deciders.
  - No Core or Agent API change.
- Files: `packages/api-contract/matrix-session.openapi.yaml`, `apps/server/contracts/matrix-session.openapi.yaml`, `apps/server/contracts/check-contract-parity.sh` and its self-test, `packages/api-contract/package.json` (`files` and `exports`), `packages/api-contract/README.md`, `apps/server/contracts/README.md`, `apps/server/docs/api/CONVENTIONS.md`, `apps/server/tests/test_customer_read_contract.py` (the `N4_OLD_CONVENTIONS` hash), and a new contract test.
- IC: IC-3 (the file half; I2 holds the route test).
- Tests:
  - `redocly lint` passes on the new file in CI;
  - parity: a one-byte change in either copy fails the parity script;
  - a lint rule refuses a mutation that drops `Retry-After` from a `409`, `429` or `503`;
  - the servers and paths match the ADR;
  - `test_the_problem_registry_and_the_conventions_table_are_one_list` still passes; the new section lists exactly the four types.
- Depends on: nothing. Flag: dark (documentation). Reviews: 3.

### Track C: Core (API seat)

**C1. The per-tenant flag, its eligibility rules, the client-API host and the handoff rule.** About 600 lines.
- Scope:
  - `Tenant` gains `matrix_session_exchange` (desired state, default off), `matrix_session_exchange_disabled_at` (set when the flag goes off), `matrix_client_api_host` (written by E1's operator, decision 3) and `matrix_session_exchange_stopped_at` (written by C3's report handler). A tenant whose flag is off and whose `disabled_at` is null was never exchange-enabled; one whose `disabled_at` is set was, and must be confirmed stopped.
  - A partial unique constraint on `realm` holds the rule among tenants with the flag on and not deleted.
  - A service function sets the flag. It refuses:
    - a `shared_realm` organisation;
    - the default community;
    - a second tenant of the same realm;
    - a realm with another tenant, **deleted or not**, whose flag is on, or whose `disabled_at` is set and which is not confirmed stopped (the rule below). Deleting a tenant clears none of these fields, so deleting and recreating a tenant on one realm waits for the old tenant's confirmed stop.
  - **Confirmed stopped**, for IC-2: `stopped_at` is at least 15 minutes old, **and** the latest report from that tenant's agent says not serving and is at most 5 minutes old (C3 records it). Both ages are measured on **Core's clock at receipt**, never on a time the agent sends. Turning a tenant's flag on clears its own `stopped_at` and `disabled_at`.
  - A validator for the host, bound to the tenant's own `server_name` (`{slug}.{KODERA_MATRIX_DOMAIN_SUFFIX}`, as the Core contract defines it): `https` only, a bare host (no path, query, fragment, port or user information), equal to `server_name` or a host under it. The suffix is a parameter, so the function stays pure.
  - **No caller in this slice.** The function and the validator are reachable from tests only.
- Files: `apps/tenancy/models.py`, a new migration, a new `apps/tenancy/matrix_exchange.py`, `apps/server/.dockerignore` and `tests/test_development_boundary.py` (the new module), and new tests.
- IC: IC-2 (the rule; C3 supplies the report).
- Tests:
  - each refusal, with a mutation;
  - two concurrent requests for two tenants of one realm: exactly one wins, through the constraint (disposable PostgreSQL);
  - the handoff rule, with T Core's receipt of the first not-serving report: refused at T plus 14 minutes, accepted at T plus 15 with a not-serving report at most 5 minutes old, refused with no not-serving report, refused when the latest report is older than 5 minutes, refused when a serving report arrived after T;
  - a never-enabled tenant of the realm does not block; a disabled, unconfirmed one does; a **deleted** tenant that was exchange-enabled blocks until it is confirmed stopped or overridden;
  - ages use Core's receipt time: an agent clock 10 minutes ahead or behind changes no outcome;
  - the host validator refuses `http`, a path, a port, user information, a sibling tenant's host (`other-slug.{suffix}`), a host under the suffix but not under `server_name`, and a look-alike (`{slug}.{suffix}.example.org`).
- Depends on: nothing. Flag: dark (no setter reachable). Reviews: 3 + audit (the host validator and the IC-2 rule).

**C2. A member set on a first owner's claim.** About 600 lines.
- Scope: a first owner's claim on a dedicated-realm organisation records a member set that lists the owner active, through the existing emitter. With a set recorded, the head is past revision 0 and `_ensure_latest` delivers it to the agent; the slice confirms that by test and changes `_ensure_latest` only if the test shows it must.
- `consumeOwnerClaim` runs under a column-scoped role with an exact insert inventory. The slice chooses one of two designs and states why:
  - **in the claim's transaction:** the role gains the grants the emitter needs, through `api_writer_role.py` and a migration, and the inventory in `dev/accept_owner_claim_consume_http.py` and `tests/test_owner_claim_consume_fixture.py` is widened to the exact new inserts;
  - **after the claim commits:** the set is recorded by the job queue's role, and the claim's own inventory is unchanged. A crash between the two must leave a set recorded at the next attempt, and the test proves it.
- Files: `apps/orgs/claim_consumption.py` and/or `apps/orgs/member_set_hooks.py`, `apps/engine_intents/services.py` (if needed), `core/db/api_writer_role.py` and a migration (first design), `dev/accept_owner_claim_consume_http.py`, `tests/test_owner_claim_consume_fixture.py`, `tests/test_engine_intents_writer_role.py`, `apps/server/CHANGELOG.md`, and tests.
- IC: IC-4 (the claim half).
- Tests:
  - a single-owner dedicated-realm workspace, claimed and never joined, has a recorded set that lists the owner active, and the agent receives it;
  - a shared-realm or community claim records nothing new;
  - the claim's scoped-role test and insert inventory pass with the chosen design;
  - a claim that fails rolls back with no set recorded.
- Depends on: nothing. Flag: **live**. Every first owner's claim on a dedicated-realm organisation now sends that organisation's agent a member set, flag or no flag. The agent then manages the owner's account as it does for an invited member. Reviews: 3 + audit (the member-set path drives deactivation).

**C3. Agent API `exchange-status` (Core half).** About 650 lines.
- Scope (decision 4): a narrow new Agent API operation, `POST /agent/v1/exchange-status`, Agent API `0.14.0`. The body is `{socket_serving, sweep_failing, last_sweep_at}`. Core:
  - refuses a credential with no `tenant_ref` (nothing written);
  - records the report time, **taken from Core's clock at receipt**, and `socket_serving` on that tenant;
  - sets `stopped_at` (Core's receipt time) on the **first** not-serving report after the flag went off, and never moves it on later not-serving reports;
  - clears `stopped_at` on any serving report;
  - surfaces `sweep_failing` to operators.
- Files: the three `agent-api.openapi.yaml` copies, `apps/engine_intents/api/views.py` and the service, `apps/tenancy/` (the report fields and a migration), `core/db/api_writer_role.py` (`UPDATE_COLUMNS` for the three report columns) with the migration that grants them, `tests/test_engine_intents_writer_role.py`, `apps/web/src/features/docs/developerDocsContent.json` and the regenerated public docs if they list the Agent API version, `packages/api-contract/README.md`, `apps/server/contracts/README.md`, and tests.
- IC: IC-2 (confirmation), IC-13 (recording).
- Tests:
  - the stop-time transitions: set once, unchanged by later not-serving reports, cleared by a serving report and by turning the flag on;
  - a credential with no tenant, or another tenant's credential, writes nothing;
  - the write runs under `kodera_api` with only the new column grants (the role test fails without them);
  - contract parity across the three copies.
- Depends on: C1. Flag: **live**. The route answers any agent credential once the Core release carrying it is deployed; it writes only the report columns, and nothing a member sees reads them until C4 and E1. No agent calls it until A4. Reviews: 3 + audit (it feeds IC-2 and the sweep-failure path).

**C4. The desired state and the advertised URL (Core `0.74.0`).** About 650 lines, most of it the mechanical files of a Core version bump.
- Scope:
  - `Tenant.matrix_session_exchange` (`readOnly`, boolean), served on `getTenant` and `listTenants`: the stored desired state, `true` exactly while the flag is on (C1's setter admits only an eligible tenant). It waits for no report. Fleet's record generator reads it to deliver the flag (FL4); clients never act on it.
    - This breaks the bootstrap loop: the URL waits for a serving report, the report waits for the socket, the socket waits for Fleet's delivery, and Fleet's delivery reads only this field.
  - `Tenant.matrix_session_exchange_url` (`readOnly`, `[string, 'null']`, `format: uri`), served on `getTenant` and `listTenants`. It is `null` unless all of these hold:
    - the flag is on and the tenant is eligible;
    - the organisation has a recorded member set;
    - the host is recorded;
    - the agent's latest report says the socket is serving and is at most 5 minutes old.
  - The value is `https://{matrix_client_api_host}/_kodera/matrix/session`.
  - A negative test: `verify_access_token` refuses a Keycloak-shaped ID token (`typ: ID`, `aud` a native client).
- Files: `apps/billing/tenant_reads.py`, and every Core-bump file listed in §1 (the three contract copies, the package version and lock, the web lock, schema, generated mocks, consumer-alignment and vocabulary tests, the developer docs and their regenerated outputs, both contract READMEs, the server version-pin tests), `apps/server/CHANGELOG.md`, and tests.
- IC: IC-4 (no URL without a set), IC-3 (the advertised value).
- Tests:
  - the URL is `null` in each case above, including a stale or not-serving report;
  - the boolean is `true` with the flag on while the URL is still `null` (no report yet), so delivery can start; it is `false` the moment the flag goes off;
  - an ID token is refused at Core on both counts (`typ` and `aud`);
  - contract parity, `regen-clean`, consumer alignment and the version pins.
- Depends on: C1, C3. Flag: **live**. Every Core read of a tenant carries the two new fields: `false` and `null` until E1 sets a flag, and the URL stays `null` until a VM reports serving. Clients act only on a non-null URL. Reviews: 3; audit recommended.

**E1. Enablement: the operator command.** About 400 lines.
- Scope: an operator management command, guarded by `require_operator_profile()`, that sets and clears the flag and records the client-API host through C1's validator (decision 7: no contract change in v1; Fleet reads the flag through C4's `Tenant.matrix_session_exchange`).
  - Enabling also emits a member set for the organisation (IC-4's second half).
  - Every change is audited.
  - The operator profiles (`config/settings/job_queue.py`, `deploy_operator.py`) read `KODERA_MATRIX_DOMAIN_SUFFIX` from the environment, as `deploy.py` does, so staging validates against its own domain.
  - A **stop override** for a tenant whose VM no longer exists and can never report again: it records an operator, a reason and the time, is audited, and is the only way to satisfy the handoff rule without a report. It keeps the 15-minute floor, counted from the later of the flag going off and the override.
- Files: a new command under `apps/tenancy/management/commands/`, `config/settings/job_queue.py`, `config/settings/deploy_operator.py`, and tests.
- IC: IC-4 (on enablement), IC-2 (enforced at the entry point).
- Tests:
  - a caller without an operator profile is refused;
  - enabling records a member set;
  - an invalid host is refused and nothing is written;
  - turning the flag off sets the URL to `null` and the boolean to `false` at once, and records `disabled_at`;
  - the handoff rule holds through the command, and the override is audited; after an override the handoff is still refused until 15 minutes past the later of the flag going off and the override;
  - the operator profile reads the domain suffix from the environment (a staging value is honoured).
- Depends on: C2, C4, A4, and **ADR-0027 Accepted** (decision 1). **This slice ends darkness on the Core side.** Reviews: 3 + audit (the setter and the stop override).

### Track A: tenant agent (API seat; audit on every slice)

The agent's slices are **strictly sequential**. They share `state.py`, `synapse.py` and `__main__.py`.

**A1. State primitives and the assertion signer.** About 550 lines.
- Scope:
  - **Durable state** in `state.py`:
    - the `jti` ledger, kept until `exp` plus 60 s;
    - the per-device watermarks, kept 15 minutes;
    - the exchanged-device ledger, which records the VM's **ledger marker** (FL2) and the **fingerprint of the signing key** in use when it was created (or none);
    - the pending re-sweep records;
    - the field for the time of the last successful pull (written from A2a).
  - **Signer** (`assertion.py`): loads the ES256 private key from a path. It refuses a key file readable by anyone but its owner, and a key that is not P-256. It signs `iss`, `aud`, `sub`, `iat`, `nbf`, `exp = iat + 30` and a random `jti`. The signing rule: a canonical lowercase UUID localpart, equal to the lowercased `sub`, and neither `kodera-agent` nor `kodera-rooms`.
  - **Configuration** (`config.py`): the ledger marker path (read whether the flag is on or off), the key path, the socket path and the accepted peer identity, all optional. These names are FL2's interface.
- Files: `tenant_agent/state.py`, `tenant_agent/assertion.py`, `tenant_agent/config.py`, `apps/server/.dockerignore` and `tests/test_development_boundary.py` (the new module), and a new `tests/test_tenant_agent_exchange_state.py`.
- IC: IC-12 (the localpart rule), plus the base for IC-6 and IC-13.
- Tests:
  - a `jti` refused after a restart; a watermark held after a restart;
  - the ledger keeps its marker and key fingerprint across a restart;
  - each signing-rule refusal, with a mutation;
  - an assertion verifies under the public key with the exact claims;
  - key-file permissions refused.
- Depends on: nothing. Flag: dark (nothing calls the signer and nothing writes the new state). Reviews: 3 + audit.

**A2a. The socket and `admit`.** About 650 lines.
- Scope:
  - **The socket:** a Unix socket at the configured path, with an `SO_PEERCRED` check against the configured peer identity and a length-prefixed JSON frame of at most 8 KiB, read under a per-frame deadline. An oversized frame or a stalled peer is dropped; neither holds the agent's loop or a sweep. It serves `admit` here and `sign_out` from A2b.
  - **The socket starts only when the socket, key and peer settings are all present**, and stops when they are removed (FL2 delivers them only with the flag). Removing them leaves the ledger and the sweeps running.
  - **No build of this slice starts the socket.** The supervisor lands here with its tests; A4 starts it from `__main__.py`, so only a build that also carries A3's sweeps and A4's report can serve `admit` (§3, release floor).
  - **`admit`**, following the ADR's eligibility steps 1 to 4:
    - `active_subjects`; `unavailable` when the last pull is more than 10 minutes old **or no pull time is recorded**;
    - `ended` for an inactive or erased subject;
    - the `auth_providers` lookup;
    - the account must be active;
    - the watermark plus 30 s.
  - It refuses a `device_id` outside `^KDR[A-Z2-7]{26}$` and applies the localpart rule.
  - `agent.poll_once` records the time of the last successful pull **only while the socket is configured**.
  - New Synapse admin call: the provider lookup.
- Files: `tenant_agent/exchange.py`, `tenant_agent/exchange_socket.py`, `tenant_agent/synapse.py`, `tenant_agent/agent.py`, `.dockerignore` and `test_development_boundary.py`, and tests.
- IC: IC-6, IC-12 (`admit` half).
- Tests:
  - every agent row of the ADR test plan for `admit`;
  - the peer-credential check (a different peer is refused);
  - Core unreachable, the agent's credential revoked, or egress blocked: `unavailable` within 10 minutes; no pull time recorded: `unavailable`;
  - an oversized frame and a stalled peer are dropped within the deadline, and a sweep pass runs meanwhile;
  - no socket without all three settings; removing them stops the socket and the sweeps go on;
  - this slice's `__main__` starts no socket, whatever the settings;
  - no `KDR`-less, `kodera-agent` or `kodera-rooms` device recorded;
  - **log-leak capture** for the agent's logs: no assertion, `jti` or `installation_id`.
- The slice's pull request records whether the realm also disables a user whose membership ends (IC-6's last sentence).
- Depends on: A1. Flag: dark (no build of this slice starts the socket, and no VM has its settings until the flag reaches it). Reviews: 3 + audit.

**A2b. `sign_out`.** About 550 lines.
- Scope: watermarks first, then admin deletion of each device, then confirmation that no device and no pusher remains. Each admin call times out at 10 s; the whole operation answers within 20 s. `sign_out` resolves the account and applies the localpart rule exactly as `admit` does, and refuses a non-`KDR` `device_id`. New Synapse admin calls: list and delete devices, list pushers.
- Files: `tenant_agent/exchange.py`, `tenant_agent/synapse.py`, and tests.
- IC: IC-1 (agent side), IC-12 (`sign_out` half).
- Tests:
  - every agent row of the ADR test plan for `sign_out`, including a missing account and a Synapse failure that keeps the watermark;
  - a slow Synapse is answered within 20 s;
  - no device of `kodera-agent`, `kodera-rooms` or a non-`KDR` device deleted;
  - log-leak capture.
- Depends on: A2a. Flag: dark. Reviews: 3 + audit.

**A3. The sweeps.** About 700 lines.
- Scope:
  - **The staleness sweep**, run on every pass, flag on or off. It holds the ledger entry while it deletes, so an `admit` for the same device waits.
  - **Ledger-loss recovery.** A ledger that is absent, or bound to another ledger marker or another key's fingerprint, is lost: the agent lists the devices of every managed account and deletes every device whose ID matches the full `^KDR[A-Z2-7]{26}$` pattern (never a prefix match) before `admit` can answer `ready`. A restore, clone or move always rewrites the marker and, with the flag on, regenerates the key (FL2), so a stale restored ledger is caught too, flag on or off. On a tenant that never had the exchange, the first start after the upgrade finds no such device and deletes nothing. The scan is paced so its admin calls stay bounded.
  - **The deactivation re-sweep:** a pending record is written before `set_deactivated`/`erase`, stamped when the account is first seen deactivated, and swept on the first pass at least 170 s later, without skipping an already-deactivated account.
  - **IC-13:** while a sweep deletion fails or cannot be confirmed, `admit` answers `unavailable`, and the failure is retried on every pass.
- Files: `tenant_agent/exchange.py`, `tenant_agent/synapse.py` (`converge` hook), `tenant_agent/__main__.py` (`Periodic`), `tenant_agent/state.py`, and tests.
- IC: IC-5, IC-13 (local half), IC-14 (logic; I1b holds the real-Synapse proof).
- Tests:
  - the staleness sweep at 24 hours with its pusher, flag on and off, and its keep at 23 hours re-admitted;
  - an `admit` during a deletion waits and its login survives;
  - a ledger absent, bound to another key, or bound to another marker with the flag off: every device matching the full pattern is gone before `ready`; no other device is touched, including one that starts with `KDR` but does not match;
  - the first start on a tenant with no exchanged device deletes nothing;
  - a re-sweep after a lost answer and a restart;
  - IC-13 as written: the admin API refused through the 24-hour deadline while the chain keeps refreshing gives no `ready`, and the device is deleted on the first pass after recovery;
  - log-leak capture.
- Depends on: A2b. Flag: **live, inert**. The sweeps run on every operated VM. With no exchanged device they delete nothing; the only effect is one device listing per managed account at the first start after the upgrade. Reviews: 3 + audit.

**A4. The agent reports its exchange status.** About 300 lines.
- Scope:
  - once per pass, the agent sends C3's report. A `404` from a Core that predates C3 is logged once and the report is retried with back-off, never in a tight loop;
  - **`__main__.py` starts A2a's socket supervisor**, so the socket exists only in builds that also carry A3's sweeps and this report.
- Files: `tenant_agent/core_api.py`, `tenant_agent/__main__.py`, and tests.
- IC: IC-13 (reported within one pass), IC-2 (the signal).
- Tests: a failing sweep is reported within one pass; the socket's state is reported as it is (serving with settings, not serving without); the built `__main__` starts the socket with all three settings and not otherwise; a `404` causes no retry storm; contract parity with C3's fixture.
- Depends on: A3, C3 (and C3 deployed before any agent carrying A4). Flag: **live**. Every agent sends one small authenticated request per pass; the socket starts only where FL2 delivered its settings, which happens only with the flag. Reviews: 3 + audit (it feeds the revocation sweeps' failure path and starts the admit path).

### Track M: the `matrix-session` service (API seat)

**M0. Shared HTTP primitives, extracted from room-access.** About 500 lines, mostly moved code.
- Scope (decision 8): move the limiter, the bounded header stream, the bounded threaded server, the bounded body read and the client-address key out of `room_access/server.py` into a small shared package with public names. Room-access imports them from there. **No behaviour change.** No service imports another service's private names, now or later.
- Files: a new `apps/server/service_http/` (proposed: `__init__.py`, `limiter.py`, `bounded.py`), `apps/server/room_access/server.py`, `apps/server/Dockerfile` (one `COPY` line), `.dockerignore` and `test_development_boundary.py`, and tests.
- IC: none directly. It is the base for IC-7's limits in M2.
- Tests:
  - the existing room-access suites (`test_room_access.py`, `test_room_access_admission.py`, `test_h2_3_room_access.py`) pass unchanged;
  - new unit tests for the shared package's public API;
  - an import-boundary test: the package imports no Django, no `apps/` and no `room_access`;
  - the image check: `room_access.server` and the shared package import inside the built image.
- Depends on: nothing. Flag: **live** (a refactor of the running room-access limiter and client-address key; intended to change nothing). Reviews: 3, each checking the moved code line by line against the original; audit recommended.

**M1. ID token verification and the JWKS cache.** About 700 lines.
- Scope: `matrix_session/id_token.py` checks every header and payload rule of the ADR's "The service checks it as a Keycloak ID token", reusing the parsing helpers of `services/identity/access_tokens.py`, which this slice exposes under public names (no behaviour change for Core). `matrix_session/jwks.py` implements IC-8:
  - discovery from the pinned issuer's metadata;
  - a 10-minute cache;
  - single-flight refetch, at most once per 60 s, on an unknown `kid`;
  - `use` must be `sig` or absent, and `kty`/`crv` are bound to `alg` (RSA of at least 2048 bits, P-256);
  - stale keys serve for up to 24 hours while the issuer is down, then `503`.
- Files: `apps/server/matrix_session/__init__.py`, `id_token.py`, `jwks.py`, `services/identity/access_tokens.py` (public names), and `tests/test_matrix_session_id_token.py`.
- IC: IC-8.
- Tests:
  - every `401` reason in the ADR test plan, each with a mutation;
  - a real Keycloak logout token and refresh token refused (synthetic ones until I1 supplies captured ones; no private key committed);
  - a flood of unknown `kid` values makes at most one fetch a minute;
  - an encryption key is refused, and so is a mismatched `kty`;
  - keys served stale for 24 hours with the issuer down, then `503`;
  - Core's existing token tests pass unchanged;
  - an import-boundary test: no Django and no `apps/` import.
- Depends on: nothing. Flag: **live**. Exposing the parsing helpers under public names edits Core's running token verifier; it is intended to change nothing, and Core's token tests pass unchanged. The new `matrix_session` modules run in no process. Reviews: 3 + audit (it parses attacker input at the admit path's front door).

**M2. The HTTP server, the limits and the logging.** About 750 lines.
- Scope:
  - **Bounds:** body at most 2 KiB, JSON only; the bearer value at most 8 KiB (larger is `431`); problem documents, `X-Request-Id` and `Cache-Control: no-store`; no CORS headers.
  - **Limits:** per address, taken only from `X-Forwarded-For`, before verification, at least 40 requests a minute; per subject, 30 a minute after verification; the login bucket (a burst of 4, then one every 10 minutes) charged only when a login is attempted. `Retry-After` on every `409`, `429` and `503`.
  - **Devices:** the `device_id` derivation, and the per-device lock, taken in a fixed order for the two devices of a sign-out.
  - **Logging:** the ADR's logging rule.
- The agent client and the Synapse login are behind interfaces, faked here.
- Files: `matrix_session/server.py`, `limits.py` (built on M0's shared package), `device.py`, `problems.py`, `logging.py`, and tests.
- IC: IC-7 (service half), IC-11 (service log half).
- Tests:
  - the bounds, content-type, `431` and no-CORS rows;
  - 40 subjects from one address meet no `429`;
  - a client-supplied `X-Forwarded-For` does not move the count;
  - the derivation is stable and separates `role`, `server_name` and issuer; a malformed `installation_id` is refused;
  - the lock serialises an exchange and a sign-out in both orders;
  - `not-ready` leaves the login bucket untouched;
  - the **log-leak capture** of every line.
- Depends on: M0 (M1 is faked). Flag: dark. Reviews: 3 + audit (the admit path: the pre-verification limit, the client address, the device lock and the logging rule).

**M3. Agent client, Synapse login, sign-out route, entry point.** About 650 lines.
- Scope:
  - the socket client;
  - the outcome mapping (`ready` → login; `not-ready`/`signed-out` → `409`, with the signed-out `Retry-After` formula; `ended` → `403`; `replayed` → `401`; `unavailable` → `503`);
  - `POST /_matrix/client/v3/login` to `http://synapse:8008` with `org.matrix.login.jwt`, `refresh_token: true`, the derived `device_id` and a 20 s timeout. A timeout is answered `503` and delivers no token. Synapse's `429` is passed on;
  - the login call carries the address the edge set, in `X-Forwarded-For`, to the listener that trusts it (`x_forwarded` on port 8008), so Synapse's per-address limit counts members separately (ADR "The client's address"). A client-supplied value is never forwarded;
  - the `/sign-out` route: `204` only on `done`;
  - `python -m matrix_session`: exactly one issuer, else the process exits;
  - a `/health` route on the internal port only;
  - the `Dockerfile` `COPY`, and every `matrix_session/` module in `.dockerignore` and `test_development_boundary.py`;
  - a Community negative case: `configure_synapse.py` emits no `jwt_config` (ADR: "The Community stack is unchanged"). It goes in the existing `deploy/community/test_bounded_sso.py`, so CI's Community suite discovery needs no change.
- Files: `matrix_session/agent_client.py`, `synapse_login.py`, `__main__.py`, `config.py`, `README.md`, `apps/server/Dockerfile`, `.dockerignore`, `test_development_boundary.py`, `deploy/community/test_bounded_sso.py`, and tests.
- IC: IC-1 (service side), IC-7 (forwarding to Synapse), IC-11.
- Tests:
  - each outcome mapped, with `request_id` and `X-Request-Id`;
  - the login call to Synapse carries the edge-set address, and a request with a client-supplied `X-Forwarded-For` behind the edge forwards the edge's value only;
  - the `signed-out` `Retry-After` with the realm's clock 0, 10 and 30 s behind;
  - login timeout → `503`, no token;
  - `/sign-out` answers `503` when a device or pusher is not confirmed gone;
  - the process can read no signing key and no admin token (it runs with a configuration that has none);
  - zero or two issuers stop the process;
  - log-leak capture across the service and a fake agent;
  - the image builds and `python -m matrix_session` imports inside it;
  - the Community stack renders no `jwt_config`.
- Depends on: M1, M2 and A2b (the frame format). Flag: dark (no VM runs the container until the flag reaches it). Reviews: 3 + audit (the admit path).

### Track FL: Fleet (Fleet owner)

Fleet slices land in Fleet's private repository and follow its own review rules, plus the three independent reviews. Each is described here by what the tenant VM must provide.

**FL1. Tenant profile: the `matrix-session` process and Synapse `jwt_config`, behind the flag.** About 700 lines.
- Contract:
  - with the flag off, the VM has no `matrix-session` process, no `jwt_config`, no socket directory mount and no edge endpoint for the service;
  - with the flag on, `matrix-session` runs from Core's image pinned by digest, with every capability dropped and a read-only root filesystem, under a process identity no other process on the VM shares (open decision 5); it has the socket directory and the issuer trust configuration read-only, and no signing key and no administrator token; it listens on the VM's internal network only;
  - the socket directory is shared only by the agent and `matrix-session`, and no backup includes it;
  - `jwt_config` carries ES256, the agent's **public** key, `subject_claim: sub`, `issuer: kodera-matrix-session`, `audiences: ["synapse:{server_name}"]`. The key's form follows I1's result (decision 6): a file when the pinned Synapse accepts it, otherwise inline. In both forms it is exactly one SubjectPublicKeyInfo P-256 `PUBLIC KEY` PEM block, checked by the generator's self-test. The file holds only the public key and is separate from the agent's key directory, which is never mounted into Synapse.
- **Fail closed:** the generator writes `jwt_config` only with a public key read back from **that VM's own** key file (FL2). With no such key, the flag counts as off for FL1: no `jwt_config`, no `matrix-session`, no route. No fixture key ever reaches a real VM's render.
- The generator refuses (ADR "Generator" tests): another algorithm; a symmetric secret; a private key; anything but exactly one SubjectPublicKeyInfo P-256 `PUBLIC KEY` PEM block, in either form; a missing `issuer` or `audiences`; an `oidc_issuer` outside the Kodera-operated Keycloak origin.
- IC: none directly (ADR "Generator" tests); it enables IC-1, IC-6 and IC-12 on a real VM.
- Tests: each refusal with its mutation; nothing of the above without the flag; nothing of the above with the flag but no key read back from the VM; a golden render with the flag and a test key generated at test time, in the form I1 recorded; the one-block self-test fails on a second block, a private key, a certificate and another curve, in the file form and inline; Synapse's mounts include no part of the agent's key directory (a mutation adds one, and the check fails).
- Depends on: nothing. Flag: dark (nothing sets the flag on a VM until FL4). Reviews: 3 + Fleet owner + audit (Synapse's login trust and the socket boundary).

**FL2. The agent on the VM: key pair, socket, configuration.** About 500 lines.
- Contract:
  - **Key pair:** one ES256 (P-256) pair, generated **on the VM** by the converge, only while the flag is on, written atomically. The private half is readable only by the agent's process, never leaves the VM, is never backed up, and is never placed in any secret store, vault or repository. The public half is read back for FL1's render. The converge's output, registered results and logs hold no private key material.
  - **No copy survives a copy of the VM:** a restore, a volume snapshot, a VM image or a tenant move is followed by forced regeneration, and Synapse restarts with the new public key.
  - **The ledger marker:** a random value FL2 writes on the VM whether the flag is on or off, at A1's marker path, kept out of every backup and snapshot. Every restore, snapshot restore, image clone and tenant move rewrites it and, with the flag on, regenerates the key; the agent then treats its ledger as lost (A3). A volume-snapshot restore that brings back the key and ledger together is caught by the marker.
  - **Trigger and owner:** every Fleet procedure that restores, clones or moves a VM ends with that rewrite. Owner: the Fleet owner. If the marker cannot be kept out of a provider's volume snapshot, a restore from one goes only through that procedure; Fleet records which holds.
  - **Socket configuration with the flag only:** the agent receives the socket path, the key path and the accepted peer identity (A1's names) only while the flag is on. Turning the flag off removes them, which stops the socket (A2a). The ledger and sweeps keep running.
  - **Socket:** the shared directory is mounted into the agent and `matrix-session` only.
  - **Rotation:** a runbook step run by a person. The new pair is generated on the VM by the same step; the person never handles the private half. Then `jwt_config` is rewritten, Synapse restarts, and the agent restarts.
- IC: none directly. It carries the ADR's "Signing-key disclosure" row and the "never backed up" rule.
- Tests:
  - with the flag off: no key generated, no socket settings delivered;
  - the key's mode and owner are read back;
  - no backup source lists it (a mutation adds it, and the check fails);
  - no other service mounts the key's directory (a mutation adds a mount, and the check fails);
  - the converge's output and logs carry no private key marker;
  - a second converge keeps the key and the marker; a simulated restore rewrites the marker (flag on or off) and regenerates the key (flag on);
  - no backup source lists the marker (a mutation adds it, and the check fails);
  - turning the flag off removes the socket settings.
- Depends on: A1 (the configuration names). Flag: dark. Reviews: 3 + Fleet owner + audit (signing key).

**FL3. Edge routes and log redaction.** About 300 lines.
- Contract: `POST /_kodera/matrix/session` and `POST /_kodera/matrix/session/sign-out` on the client-API origin, exact paths (no prefix match), only while the flag is on. `X-Forwarded-For` is overwritten with the peer address the edge accepted. The access log records no `Authorization` and no body on these two paths, with or without the route, so a request that arrives after the route is removed is redacted too. No CORS headers. It requires the edge to serve the client-API origin (§1).
- IC: IC-7 (edge half), IC-11 (edge half: the self-test sends a request with a marker bearer and asserts the marker is in no edge log line).
- Tests: a golden render with and without the flag; a look-alike path gets no route; the edge log-leak capture, with and without the flag; with no route, a request to either path is answered by the edge itself and its bearer is forwarded to no upstream.
- Depends on: the client-API origin interface. Flag: dark (no route without the flag). Reviews: 3 + Fleet owner + audit (bearer redaction).

**FL4. Enablement on the lab.** About 200 lines.
- Contract:
  - Core's per-tenant flag, read from `Tenant.matrix_session_exchange` (C4) and never inferred from the URL, is delivered to the VM and turns FL1, FL2's socket configuration and FL3 on or off together.
  - **Order inside the switch:** on enable, FL1 and FL3 first and the socket configuration last; on disable, the socket configuration first. A converge that fails part-way leaves no socket serving without the route and its redaction. Core advertises the URL only while the agent's latest report is serving and fresh. That freshness bounds the window after the socket stops; it does not bound an edge-route outage while the socket keeps serving. In that case the edge answers the request itself, redacts it, and forwards the bearer to no upstream (FL3).
  - **Release floor:** delivery is refused to a VM whose **running** agent or `matrix-session` image, checked by the digest actually running on it, is below the gate's floor (§3). Such a VM is converged to the floor first.
  - Delivery is limited to an explicit lab allowlist: a record outside it is refused, whatever Core says. The flag is also refused for a shared-realm or community tenant (defence in depth beside C1).
- Tests: a non-lab record with Core's flag on gets nothing; a lab record gets all three items together; turning it off removes all three; the order on enable and on disable, with a converge stopped between steps; a VM running an image below the floor gets nothing.
- Depends on: E1, FL1, FL2, FL3, the lab gate (§3), and **ADR-0027 Accepted** (decision 1). **Ends darkness on the Fleet side, for the lab only.** Reviews: 3 + Fleet owner; audit recommended.

**FL5. Enablement outside the lab.** About 50 lines.
- Contract: the allowlist widens to the staging cell, then to production tenant by tenant. FL4's order and release-floor check apply to every VM, at the staging gate's floor.
- Depends on: FL4 and the **staging gate** (§3). Each widening is a human step. Reviews: 3 + Fleet owner; audit recommended.

**Synapse pin parity (decision 9).** A check on the Fleet side, which can read this public repository, fails when I1's Synapse image differs from the one operated homeservers run. It is not a slice of this repository.

### Track I: integration proofs

**I1. Real Synapse and real Keycloak harness, run locally.** About 700 lines.
- Scope: a disposable compose stack with Synapse at the image operated homeservers pin, by digest, and Keycloak at the pinned version. Run locally, with the run's evidence attached to the pull request (decision 10). It lives under `apps/server/dev/exchange_live/`, so the unit shards never collect it.
- Synapse tests:
  - a JWT login with refresh onto an existing account and a given `device_id`;
  - refused: a wrong `iss` or `aud`, an assertion just past 150 s, a deactivated account. Accepted: an assertion just inside 150 s;
  - an exchanged member can still sign in by web SSO;
  - the `auth_providers` lookup returns `create_account`'s binding;
  - device deletion removes tokens and pusher; deactivation does the same for every device;
  - deactivation deletes devices before it sets the flag, and a login is refused once the flag is set;
  - `/logout` with an access token expired past its refresh lapse answers `200` and leaves no device and no pusher (IC-15);
  - flag off, the old call completing last: an old device's logout does not touch the new session's pusher on a shared pushkey (IC-16);
  - `X-Forwarded-For` reaches the per-address limit (IC-7);
  - a JWT login onto an existing `device_id` keeps or drops that device's pushers (ADR open question 2, recorded either way);
  - whether the pinned Synapse accepts the `jwt_config` public key in a file form (decision 6: FL1's render follows the result), and whether the image carries the JWT login's optional dependency (ADR open question 1);
  - IC-17, in order, with the same derivation inputs: (a) a re-exchange at 20 hours on the live chain returns the same `device_id`, and Synapse lists one device for it (the run records whether the first session's tokens still work); (b) the disposable device uploads device keys and one-time keys, and the harness reads back the device keys from Synapse and verifies a positive unclaimed one-time-key count without claiming a one-time key (reading `one_time_key_counts` from an empty `POST /_matrix/client/v3/keys/upload` or `device_one_time_keys_count` from `/sync`, never `/keys/claim`, so the unclaimed count stays positive just before the deletion); the device is then deleted by the administrator call the staleness sweep makes, and confirmed absent (no device, access or refresh token, device key or one-time key, to-device message or pusher for that `device_id`); a re-exchange returns the same `device_id`, and a peer that synced the device before the deletion still delivers a to-device message to it under that `device_id`. IC-16's case stays separate.
- Keycloak tests: refresh returns an ID token with `typ: ID`, `jti` and `azp` for online and offline grants; a logout token is `typ: Logout`. The captured tokens become M1's fixtures (tokens only; no private key).
- Fixture rule: tokens are captured only from this disposable local stack, never from a shared, staging or production realm. Each is committed with that stack's public JWKS beside it, and `.gitleaksignore` gains one reviewed exemption per finding in those fixture files (its format binds commit, path, rule and line; no path is exempted globally).
- Files: new `apps/server/dev/exchange_live/` (compose file, fixtures, harness), a `Makefile` target, and `.gitleaksignore`.
- Depends on: A1 (signer) for the assertion. Flag: n/a. Reviews: 3 + audit (it proves the revocation ordering).

**I1b. The agent against real Synapse.** About 400 lines.
- Scope: the same harness, running A2b's and A3's code.
  - IC-14 as written: Synapse commits the deactivation and the agent is killed before the answer; after the restart the re-sweep runs, and no token of the account is alive 170 s plus one pass later; a device registered after the re-sweep is deleted by the staleness sweep.
  - IC-5: a session opened on an attacker-chosen `installation_id` is deleted, with its pusher, by the staleness sweep (the agent's clock advanced 24 hours plus one pass); the member's own sign-out does not reach it.
  - A JWT login overlapping a deactivation leaves no access or refresh token alive after the re-sweep.
- Files: `apps/server/dev/exchange_live/`.
- Depends on: I1, A3. Flag: n/a. Reviews: 3 + audit.

**I1-CI. The harness as a CI job.** About 200 lines.
- Scope: a job inside `.github/workflows/ci-server.yml`, so the existing `ci-ok` aggregate covers it and `scripts/ci/check-ci-aggregate.py` needs no new workflow entry. Third-party actions pinned to full commit SHAs, `permissions: contents: read`.
- Files: `.github/workflows/ci-server.yml`, and `scripts/ci/check-ci-aggregate.py` or `ci-plan.py` only if the job needs a path selector.
- Depends on: I1, I1b. Flag: n/a. Reviews: 3, reviewed like code at the exact head; the product owner's explicit OK (a workflow change).

**I2. End-to-end on the lab.** About 450 lines.
- Scope: the agent, the service and Synapse, wired as Fleet renders them, on the lab tenant.
  - IC-3: a contract test posts to the exact advertised URL and to `/sign-out`, and receives no redirect.
  - IC-4: a single-owner dedicated-realm workspace, claimed and never joined, reaches `ready`.
  - IC-11: the full log-leak capture (edge + service + agent) under one marker token.
  - IC-7: a client-supplied `X-Forwarded-For` moves neither the service's per-address count nor Synapse's.
  - IC-1: a device deletion delayed past a new sign-in ends with a recovered session after one silent re-exchange, and a re-set pusher where the session carries one.
  - Room-access mints a token for an exchanged session, and the guard removes it after deactivation.
- Files: `apps/server/dev/exchange_live/` (end-to-end cases), and a lab check on the Fleet side.
- Depends on: M3, A4, FL4 (the lab flag). Reviews: 3 + audit.

### Track R and the client tracks (client seats)

The clients act only on Core's advertised URL: while no tenant advertises one, their exchange code never runs. Each platform track is sequential. The three platforms run in parallel. Client tests run in each platform's CI job (`ci-mobile.yml`, `ci-rust-desktop.yml`, `ci-web.yml`); tests that need a device or an emulator run locally, with evidence.

User-facing copy ("Open messages", "Messages are not available yet", "You no longer have access to this workspace", "Try again in a moment", "Signing out is finishing" with Retry) goes in the French and English catalogues and uses plain words, never the protocol's terms. iOS and Android slices update their app's `CHANGELOG.md` for user-facing changes; the desktop app has none.

**R1. Vault codec `KDV2`: format and vectors.** About 450 lines.
- Scope: one entry per issuer; Matrix sessions keyed by `(server_name, user_id)` inside it; additional authenticated data binding issuer, server name and user ID; a defined one-time migration from `KDV1`. Specified by a new vector file and a Rust reference implementation, as `KDV1` is. No app links the crate: the Swift and Kotlin ports are in IO1 and AN1.
- Files: `packages/kodera-rs/src/mobile_ffi.rs` (or a new `mobile_vault_v2.rs`), `packages/kodera-rs/vectors/mobile-vault-v2.txt`, and Rust tests.
- IC: IC-9 (the binding).
- Tests: the vectors round-trip; a session sealed for one issuer, server name or user ID is refused under each other value (one mutation per field); a `KDV1` entry migrates to the expected `KDV2` bytes; an unknown version is refused.
- Depends on: nothing. Flag: dark (no app reads it). Reviews: 3 + audit (vault codec).

**IO1. iOS: `KDV2`, the `installation_id` and the ID token.** About 700 lines.
- Scope: the Swift `KDV2` port; the one-time migration at first open; the `installation_id` (16 to 32 random bytes, per issuer, in that issuer's entry); a forced refresh returns its ID token, once per exchange or sign-out. Every item is stored `…ThisDeviceOnly`. The encryption store (or the key that seals it) follows the same rule when the slice that creates it lands; its proof is at the native confidential gate (§3).
- Files: `KoderaDomain/Sources/KoderaDomain/KoderaMobileFfi.swift`, `KoderaDomain/Tests/KoderaDomainTests/MobileFfiVectorTests.swift`, `KoderaAuth/Sources/KoderaAuth/KeychainSessionVault.swift`, `TokenStore.swift`, `AppAuthBackend.swift`, `KoderaAuth/Tests/KoderaAuthTests/KeychainSessionVaultTests.swift`, `AppAuthBackendTests.swift`, `apps/ios/docs/key-backup.md`.
- IC: IC-9.
- Tests:
  - the `KDV2` vectors;
  - the migration runs once, is idempotent, and a failure leaves the `KDV1` entry readable;
  - the keychain attributes of the `installation_id` and every session end in `ThisDeviceOnly` (IC-9: the backup rules exclude each item);
  - an ID token is returned once and never reused for a second call;
  - switching workspace no longer wipes the vault.
- Depends on: R1. Flag: **live**. The migration runs at first open on every installation (ADR wording). Reviews: 3 + audit.

**IO2. iOS: exchange client and fallback.** About 750 lines (split into the client and the fallback selection if over).
- Scope: the `Tenant` read from Core; the URL check; no redirect, no proxy; the answer table; the back-off with jitter; `409` once; the user ID ends in `:{server_name}`; the fallback only behind "Open messages" and only where B13 and the platform fix merged; the exchange replaces `MatrixSsoAuthorizerBackend` where Core advertises it.
  - **Compiled off:** the exchange sits behind a build-time switch, off in this slice. A build cut between IO2 and IO3 never exchanges, so no exchanged session exists without IO3's sign-out rule. IO3 turns the switch on.
  - New app-level tests go in a new `KoderaAppTests` class, never in `AppSessionModelTests`: CI's `scripts/ci/validate-app-session-results.py` holds that class's closed method list (`EXPECTED_METHODS`). A slice that must add a method there edits that list too.
- Files: a new `KoderaAuth/Sources/KoderaAuth/MatrixSessionExchange.swift`, `MatrixSsoAuthorizerBackend.swift`, `KoderaClient/Sources/KoderaClient/CoreWorkspaceClient.swift`, `MatrixRoomClient.swift`, `App/AppSessionModel.swift`, `App/Resources/Localizable.xcstrings`, `apps/ios/CHANGELOG.md`, and tests.
- IC: IC-9 (sessions stored by IO1's vault); the ADR's client rows.
- Tests (ADR client rows):
  - no request at all to any exchange URL when Core advertises none, one outside `server_name`, a non-`https` one, one with a port, user information, query or fragment, or one that redirects;
  - no proxy is used;
  - `404`, `405` or a persistent `502` lead to the fallback rule; the back-off waits (about 15, 30, 60 s, with jitter bounds) and a longer `Retry-After` is honoured;
  - `409` retried once with a fresh ID token, then the fallback; `401`, `403` and `429` never fall back; `403` ends that homeserver only;
  - a refused Matrix refresh leads to a silent re-exchange with a fresh ID token; a `401` from the exchange does not count toward Core's repeated-`401` rule;
  - first launch reaches a synced workspace with no browser sheet (fakes);
  - SI-03's regression: the scene going inactive during the exchange cancels nothing;
  - with the switch off, no exchange request is made even where Core advertises a URL;
  - no `notifications` exchange is ever requested: iOS sends only the `app` role until B2 ships the extension (ruling 2, §5).
- Depends on: IO1, K1, C4. Flag: dark (compiled off, and runs only where Core advertises a URL). Reviews: 3 + audit (where the credential is sent).

**IO3. iOS: sign-out rule, sealed intent, re-exchange.** About 750 lines.
- Scope: each session ended by its route; a sealed intent, stored `ThisDeviceOnly`, storing `issuer`, `subject`, `homeserver` plus the call inputs (`installation_id` and that session's Matrix access token(s) for step-2 fallback, never the realm grant), replayed at start and on network return; never dropped: every pending intent of an issuer completes before any new exchange for it, and until then a new sign-in shows that sign-out is finishing, with Retry; the pusher re-set at every start; the 20-hour re-exchange from background refresh (the system `BackgroundTasks` framework); IO2's switch turned on.
  - **Background refresh lives in `apps/ios/App/Info.plist`**, not `project.yml`: `project.yml` sets `INFOPLIST_FILE: App/Info.plist` with `GENERATE_INFOPLIST_FILE: "NO"`. `UIBackgroundModes` gains `fetch`, and `BGTaskSchedulerPermittedIdentifiers` lists the one re-exchange identifier.
  - The iOS resource gate today requires exactly `audio` and `voip`, and its self-test proves that `fetch` is refused. This slice changes the check to exactly `audio`, `fetch` and `voip` plus the one permitted identifier, and moves the self-test's refusal case to another mode (for example `processing`), with a new case for a wrong identifier.
  - New app-level tests follow IO2's rule (a new class, not `AppSessionModelTests`).
- Files: a new `KoderaAuth/Sources/KoderaAuth/SignOutIntentStore.swift`, `Revocation.swift`, `App/AppSessionModel.swift`, `KoderaClient/Sources/KoderaClient/PushWakeupCoordinator.swift`, `apps/ios/App/Info.plist`, `apps/ios/scripts/ci/check-app-resources.py`, `apps/ios/scripts/ci/check-app-resources.selftest.sh`, `apps/ios/CHANGELOG.md`, and tests.
- IC: IC-1 (client), IC-9 (the intent), IC-10, IC-15 (client), IC-16, IC-17 (client).
- Tests:
  - IC-10: a sign-out with the network off shows the workspace signed out at once; at the next start with a network, the fake server sees each device and pusher ended;
  - IC-15: a sign-out made offline and replayed 25 hours later calls `/logout` with the expired token; `200`, or `401 M_UNKNOWN_TOKEN` without `soft_logout`, counts as done;
  - IC-16: no pending intent is ever dropped, and no exchange starts while one is pending for that issuer: (a) the same account on the same installation: the intent completes, then the new exchange, and the old refresh token is refused afterwards; (b) two subjects of one issuer sharing an installation, and homeserver binding: before Bob's exchange, Alice's device is gone (falling back to step 2 with Alice's sealed session token after Bob's realm sign-in replaces Alice's grant) and her old refresh token is refused; a `204` from a `/sign-out` sent with Bob's grant leaves Alice's intent pending; an intent sealed for homeserver A never sends credentials to homeserver B, and even a mismatched `204` returned for homeserver B (no such device there) leaves the intent pending; Bob's session, created after, survives; (c) a rotated `installation_id`: A's intent completes and A is gone, and B, created after, survives; (d) offline: no exchange starts, the "sign-out is finishing" notice shows with Retry, and on reconnect the order holds; a replay touches only what its intent names; a session that carries a pusher has it set again at every start;
  - IC-1: a late deletion after a new sign-in leads to one silent re-exchange, a recovered session and, where the session carries one, a re-set pusher;
  - IC-17: the vault keeps the `installation_id` across re-exchange; a session that carries a pusher has it set again after every re-exchange, before it is reported ready; a session with no applicable pusher (no pushkey in B1) is reported ready without registration. The encryption-store tests are at the native confidential gate (§3);
  - the sealed intent's keychain class ends in `ThisDeviceOnly`;
  - sign-out of one workspace leaves the others; sign-out without a realm grant logs the app's device out (both iOS devices with B2, IO4); sign-out in the fallback state and after a flag rollback;
  - `/sign-out` `503` gets one retry, then step 2;
  - the 20-hour re-exchange is scheduled and runs from background work;
  - the resource check and its self-test pass in `ci-mobile.yml`: `audio`, `fetch` and `voip` accepted, any other mode or identifier refused;
  - IO2's tests run with the switch on.
- Depends on: IO2. Flag: **live**. The sign-out rule and the sealed intent also apply to today's interactive sessions. Reviews: 3 + audit (the device's revocation path).

**IO4. iOS: the notification extension's session.** About 500 lines.
- Scope: the `notifications` session exchanged by the app into the shared keychain access group; the extension's own refresh; it holds no realm credential; a lapsed session shows B2's generic notice and is marked for the app to re-exchange; the app claims the entry before sign-out.
- Files: `KoderaAuth` (shared-group access in `KeychainSessionVault.swift`, `Revocation.swift`), the extension's session code in the extension target, and tests. The extension target itself, its `keychain-access-groups` entitlement and its packaging are **not** in this plan: today `apps/ios/project.yml` has only the app and its tests, and `Kodera.entitlements` has no access group.
- IC: IC-9, IC-10.
- Tests:
  - the extension's items are `AfterFirstUnlockThisDeviceOnly` in the access group;
  - the extension and the app refresh their own sessions with no lost refresh token;
  - the app's claim before sign-out stops the extension from rotating the chain;
  - the extension's store holds no realm credential;
  - a lapsed session shows the notice and is re-exchanged by the app.
- Depends on: IO3 and the notification service extension target (push contract B2). Flag: dark. Reviews: 3 + audit.
- Gate: B2's, not B1's staging gate (ruling 2, §5). Its proofs (IC-9's extension items, IC-10's claim before sign-out) are checked at B2's gate.

**AN1. Android: `KDV2`, the `installation_id` and the ID token.** About 700 lines.
- Scope: the Kotlin `KDV2` port and the one-time migration; the `installation_id`; a forced refresh returns its ID token once. Storage is excluded from Auto Backup and device transfer, with keys in the Android Keystore; the encryption store follows the same rule when the slice that creates it lands.
- Files: `domain/src/main/kotlin/io/kodera/android/domain/KoderaMobileFfi.kt`, `domain/src/test/.../MobileFfiVectorTests.kt`, `client/src/main/kotlin/io/kodera/android/client/RustSessionVault.kt`, `app/src/main/kotlin/io/kodera/android/auth/SessionStorage.kt`, `AppAuthBackend.kt`, `app/src/main/res/xml/backup_rules.xml`, `data_extraction_rules.xml`, `app/src/test/.../auth/SessionStorageTests.kt`, a new `AppAuthBackendTests.kt`, `apps/android/docs/key-backup.md`.
- IC: IC-9.
- Tests: the vectors; the migration (once, idempotent, failure keeps `KDV1`); a unit test parses both backup rule files and fails if any new store is included; the key is Keystore-backed; an emulator backup-and-restore run holds no session and no `installation_id` (local, with evidence); an ID token returned once.
- Depends on: R1. Flag: **live** (the migration at first open). Reviews: 3 + audit.

**AN2. Android: exchange client and fallback.** About 750 lines.
- Scope: as IO2, replacing the refused Matrix callback path, and compiled off until AN3 turns the switch on.
- Files: a new `client/.../MatrixSessionExchange.kt`, `client/.../CoreWorkspaceClient.kt`, `client/.../MatrixRoomClient.kt`, `app/.../session/SessionController.kt`, `app/src/main/res/values/strings.xml` and `values-en/strings.xml`, `apps/android/CHANGELOG.md`, and tests.
- IC: as IO2.
- Tests: IO2's list, without SI-03 (iOS only), plus: the Matrix callback path is never opened where Core advertises a URL.
- Depends on: AN1, K1, C4. Flag: dark. Reviews: 3 + audit.

**AN3. Android: sign-out rule, sealed intent, re-exchange.** About 700 lines.
- Scope: as IO3, including turning AN2's switch on. Background re-exchange through the platform's `JobScheduler`, which adds no dependency (WorkManager would be a new dependency, §4). Push handling stays in the app's process, which serialises its refreshes.
- Files: a new `SignOutIntentStore.kt`, `app/.../session/SessionController.kt`, `TelecomPushCoordinator.kt`, `AndroidManifest.xml` (the job service), `apps/android/CHANGELOG.md`, and tests.
- IC: IC-1 (client), IC-9 (the intent), IC-10, IC-15 (client), IC-16, IC-17 (client).
- Tests: IO3's list, IC-17 included, without the two-device iOS case and the iOS resource-check row.
- Depends on: AN2. Flag: **live** (as IO3). Reviews: 3 + audit.

**DK1. Desktop: storage, the `installation_id` and the ID token.** About 500 lines.
- Scope: issuer-keyed entries and Matrix sessions keyed by `(server_name, user_id)` in the host's keychain backend; the `installation_id`; `desktop_oidc.rs` returns the ID token of a forced refresh once. Items must not synchronise or roam: macOS items are not synchronisable; on Windows, the Credential Locker can roam with a Microsoft account, so DK1 proves the items do not roam or stores them elsewhere; Linux Secret Service items are local.
- Files: `apps/desktop/src-tauri/src/keychain.rs`, `keychain/tests.rs`, `gui/desktop_oidc.rs`, and tests.
- IC: IC-9.
- Tests: each item's non-synchronising attribute per platform backend; the Windows no-roaming proof; an ID token returned once; existing keychain tests pass.
- Depends on: nothing (desktop does not use `KDV1`). Flag: dark (nothing stores an exchanged session yet). Reviews: 3 + audit.

**DK2. Desktop: the exchange in the host, over IPC.** About 750 lines.
- Scope: the Rust host performs the exchange (ADR "Desktop") with the same URL check, no redirect, no proxy, answer table and back-off; a new IPC command; `@kodera/web` calls it when it runs in the host and keeps its browser behaviour unchanged. Compiled off in the host until DK3 turns the switch on.
- Files: a new `apps/desktop/src-tauri/src/matrix_exchange.rs`, `gui/ipc_bridge.rs`, `gui/tests/ipc_security.rs`, `apps/web/src/auth/matrix.ts`, `apps/web/src/auth/desktopOidc.ts`, `apps/web/src/auth/matrix.test.ts`, the `@kodera/web` French and English messages, and tests.
- IC: as IO2.
- Tests: IO2's list in Rust; the IPC command is refused from any origin but the app's; the browser build makes no exchange call.
- Depends on: DK1, K1, C4 (the `Tenant` field in `schema.d.ts`). Flag: dark. Reviews: 3 + audit.

**DK3. Desktop: sign-out rule, sealed intent, re-exchange.** About 600 lines.
- Scope: as IO3, in the host, with the 20-hour re-exchange on the host's timer, including turning DK2's switch on.
- Files: `apps/desktop/src-tauri/src/workspace_session.rs`, `workspace_session/tests.rs`, a new intent store beside `keychain.rs`, and tests.
- IC: IC-1 (client), IC-9 (the intent), IC-10, IC-15 (client), IC-16, IC-17 (client).
- Tests: IO3's list, IC-17 included, without the two-device iOS case and the iOS resource-check row.
- Depends on: DK2. Flag: **live** (as IO3). Reviews: 3 + audit.

## 3. Order, parallelism and gates

```text
Wave 1 (parallel):  K1 | C1 | C2 | A1 | M0 | M1 | FL1 | I1 | R1 | DK1
Wave 2:             C3 (after C1) | A2a (after A1) | M2 (after M0) | FL2 (after A1) | FL3 | IO1, AN1 (after R1)
Wave 3:             C4 (after C1, C3) | A2b (after A2a)
Wave 4:             A3 (after A2b) | M3 (after M1, M2, A2b) | IO2, AN2, DK2 (after K1, C4 and their wave-1/2 slice)
Wave 5:             A4 (after A3, C3) | I1b (after I1, A3) | IO3, AN3, DK3
Wave 6:             E1 (after C2, C4, A4; ADR Accepted) | I1-CI | IO4 (after IO3 and the extension target; B2's gate, §5)
Lab gate ->         FL4 (after E1, FL1-FL3; ADR Accepted) -> I2 on the lab
Staging gate ->     FL5: the staging cell, then production tenant by tenant
```

- **Strictly sequential:**
  - A1 → A2a → A2b → A3 → A4 (they share `state.py`, `synapse.py` and `__main__.py`);
  - C1 → C3 → C4 → E1 (they share `apps/tenancy/`, the migration chain and the contract files);
  - M0 → M2 → M3 (M2 builds on M0's package; M0 and M3 both edit `apps/server/Dockerfile`);
  - I1 → I1b → I1-CI;
  - FL4 → I2, and FL4 → FL5;
  - each client track (R1 → IO1 → IO2 → IO3 → IO4; R1 → AN1 → AN2 → AN3; DK1 → DK2 → DK3).
- **Safe in parallel:** every track against every other track, except for the shared files below. M0 and M1 run in parallel; M1 and M2 run in parallel; they meet at M3.
- **Shared files.** Each is append-mostly. Slices of one wave merge in the order listed, and the next rebases:
  - `apps/server/.dockerignore` and `apps/server/tests/test_development_boundary.py`: C1, A1, M0, A2a, A3 (if it adds a module), M3;
  - the contract files: K1 (the new file, the parity script, the `N4_OLD_CONVENTIONS` hash), then C3 (Agent API `0.14.0`), then C4 (Core `0.74.0`). Each takes the next free version at merge time, since other work may bump the same contracts. Shared among them: `packages/api-contract/README.md`, `apps/server/contracts/README.md`, `apps/web/src/features/docs/developerDocsContent.json` and its generated outputs, and `apps/server/tests/test_customer_read_contract.py`;
  - `apps/server/core/db/api_writer_role.py` and its role test: C2 (first design), C3;
  - `apps/server/CHANGELOG.md`;
  - `apps/server/Dockerfile`: M0, then M3;
  - `apps/web/src/auth/` and the web messages: DK2 only, after C4.
- **Merge before acceptance** (decision 1, corrected reading in §5): only **dark** slices. The live slices (C2, C3, C4, A3, A4, M0, M1, IO1, AN1, IO3, AN3, DK3) waited for ADR-0027 `Accepted`. It was accepted on 2026-12-10, so they may now merge, each once its own dependencies have merged.

### Release floor (binds the flag to running code)

"Merged and green" is a property of the repository; the flag reaches a VM. Each gate therefore also binds to what the receiving VM runs:

- **In the code:** the agent serves the socket only from a build that carries A3's sweeps and A4's report, because A2a's socket is started from `__main__.py` only in A4. No image built between A2a and A4 can serve `admit`, whatever its settings.
- **The floor:** for each gate, the first Core image (it carries the agent, `matrix-session` and Core) built from a commit that contains every slice the gate lists, merged and green. The operator records it when the gate is declared met.
- **On the VM:** FL4 and FL5 refuse to deliver the flag to a VM whose **running** agent or `matrix-session` image, checked by the digest actually running there, is below the floor. A VM is converged to the floor first, then receives the flag. A rollback below the floor removes the flag first.
- **On Core:** the Core release serving the tenant carries C1 to C4 and E1; E1's command cannot run otherwise.

### Lab gate (before FL4 delivers the flag to the lab)

ADR-0027 `Accepted`; K1, C1 to C4, A1 to A4, M0 to M3, FL1 to FL3, I1 and I1b merged and green; decisions 5 and 6 (closed on 2026-12-10, §5) implemented by FL1 and FL2; the lab VM running images at or above the lab floor; and every row of the table below marked "lab" proven. Fleet confirms each interface of §1 on the lab VM.

### Staging gate (before FL5 delivers the flag to any VM outside the lab)

The flag reaches no VM outside the lab until **I1, I1b, I2 and every client slice** (R1, IO1 to IO3, AN1 to AN3, DK1 to DK3; IO4 is gated with B2, §5) are merged and green, **I1-CI is merged and its job green in CI**, **the Fleet-side Synapse pin parity check passes**, each receiving VM runs images at or above the staging floor, and **every proof of IC-1 to IC-17 that the table below gates at B1 staging (or at the lab) passes**. Proofs gated at B2 run at B2's gate; proofs gated at the native confidential gate run before confidential rooms are enabled on a native client, in the slice that creates the native encryption store. The manual staging rows (§4) then run on the staging cell before any production tenant.

| IC | Proofs | Gate |
|---|---|---|
| IC-1 | A2b (10 s / 20 s bounds); M3 (`204` only on `done`); IO3, AN3, DK3 (late deletion recovered; pending intents completed before any new exchange); I2 (end to end) | agent and service halves: lab; the rest: staging |
| IC-2 | C1 (14 / 15 minutes after Core's receipt of the first not-serving report, no stop, stale report, later serving report, never-enabled and deleted tenants, Core's clock); C3 (stop-time transitions); E1 (through the command, the audited override and its floor) | lab |
| IC-3 | K1 (file); I2 (exact URL and `/sign-out`, no redirect) | staging |
| IC-4 | C2 (claim records a set); E1 (enabling records a set); C4 (no URL without a set); I2 (single owner reaches `ready`) | staging |
| IC-5 | A3 (24 h / 23 h); I1b (attacker-chosen installation swept; the member's sign-out does not reach it) | lab |
| IC-6 | A2a (three causes → `unavailable` within 10 minutes; realm-disable finding recorded) | lab |
| IC-7 | M2 (service); M3 (edge-set address forwarded to Synapse); FL3 (edge); I1 (Synapse's count); I2 (a client-supplied header moves neither count) | I2: staging; the rest: lab |
| IC-8 | M1 (including 24 hours stale, then `503`) | lab |
| IC-9 | R1 (binding); IO1, AN1, DK1 (backup and sync exclusion of the `installation_id` and the sessions; restore check); IO3, AN3, DK3 (the intent); IO4 (extension items); the encryption store's exclusion; the manual restore row (§4) | R1, IO1, AN1, DK1, IO3, AN3, DK3: B1 staging; IO4: B2's gate; the encryption store: native confidential gate; the manual restore row: production (it runs on the staging cell before any production tenant) |
| IC-10 | IO3, AN3, DK3 (offline sign-out completed at next start, including after a rotated `installation_id`); IO4 (claim before sign-out) | IO3, AN3, DK3: B1 staging; IO4: B2's gate |
| IC-11 | M2, M3, A2a, A2b, A3 (per-process captures); FL3 (edge marker, with and without the route); I2 (all three under one marker) | per-process: lab; I2: staging |
| IC-12 | A1 (localpart rule); A2a, A2b (`KDR` pattern, `sign_out` resolves as `admit`); A3 (full pattern in ledger-loss recovery) | lab |
| IC-13 | A3 (unavailable while failing; the 24-hour case with the chain refreshing); A4 (reported within one pass); C3 (recorded and surfaced) | lab |
| IC-14 | A3 (logic); I1b (kill before the answer, restart, re-sweep) | lab |
| IC-15 | I1 (real `/logout` past the refresh lapse); IO3, AN3, DK3 (offline replay 25 hours later). If I1's case fails at the pinned version, the push gateway rejecting the pushkey (B2) is the fallback, and the staging gate waits for it | staging |
| IC-16 | I1 (shared pushkey, old call last); IO3, AN3, DK3 (completion before any new exchange: same account, two subjects on one installation with step-2 fallback when grant replaced, homeserver binding `204` from homeserver B leaves intent pending, rotated `installation_id`, offline; replay scope; pusher re-set at start) | staging |
| IC-17 | I1 (Synapse's device semantics: (a) re-exchange at 20 hours on the live chain, one `device_id` and one device; (b) device and one-time keys seeded, device keys read back and unclaimed one-time-key count read back without claiming via `one_time_key_counts` from empty `/keys/upload` or `device_one_time_keys_count` from `/sync`, never `/keys/claim`, then after a confirmed sweep no device, token, device or one-time key, to-device message or pusher left, the same `device_id`, and a peer that knew the device still delivers a to-device message to it); IO3, AN3, DK3 (the `installation_id` kept; a pusher-bearing session's pusher re-set before it is ready; a session with no applicable pusher ready without registration); the encryption-store tests (identity kept after a sweep; a new `installation_id` without the store; a store-wiping sign-out retires the `installation_id`) and the confidential crypto interop (a peer that knew the device still exchanges confidential messages with it after the sweep) | I1, IO3, AN3, DK3: B1 staging; the encryption-store tests and the crypto interop: native confidential gate (before confidential rooms are enabled on a native client) |

## 4. Needs a human

| Item | Who | Why |
|---|---|---|
| ~~ADR-0027 moved to `Accepted` (Rollout step 1), with the deviations listed in §5~~ Done on 2026-12-10 | Founder, on the API and security seats' review with Fleet's confirmation | E1, FL4, FL5 and the live slices waited for it (decision 1) |
| Production deploys: the Core releases with C1, C2, C3, C4 and E1 migrations (C3 before any agent carrying A4); the Core image carrying `service_http/` and `matrix_session/`; Fleet's converge of the tenant profile, the agent and the edge on every operated tenant | Operator | Agents never deploy to production. Staging deploys follow the owner's standing deployment rules |
| Turning the flag on and recording the client-API host: lab, then the staging cell, then each production tenant | Operator, through E1's command | An operator-only operation by design |
| Widening FL4's allowlist (FL5): staging cell, then each production tenant | Operator with the Fleet owner, after the staging gate | Delivery outside the lab is a human decision |
| E1's stop override for a tenant whose VM is gone | Operator, reviewed by the security seat | The only path around the IC-2 report |
| **Signing key** | Nobody by hand | The ADR rule holds: the private key is generated on the VM by Fleet's converge, never leaves it and is never backed up. Nothing of the key goes to any secret store, vault or repository (decision 2). Any copy of the VM regenerates it. Rotation is a runbook step a person runs, without handling the private half (FL2) |
| ~~Open decisions 5 and 6~~ Closed on 2026-12-10 (§5) | Fleet owner | They shape FL1 and FL2 |
| The release floor for each gate, and the running-digest check before each delivery (§3) | Operator, with the Fleet owner | The flag must never reach a VM running images older than the gate's merged, green slices |
| The ledger marker and its rewrite in every restore, clone and move procedure, and whether a provider volume snapshot can bypass that procedure (FL2) | Fleet owner | A copied VM must never keep a ledger that matches its key |
| A possible new dependency: Synapse's JWT login extra in the pinned image | Fleet, API seat | ADR open question 1. I1 decides it. If it is missing, the image or the pin changes, which is a supply-chain change |
| A possible new dependency: Android WorkManager | Android seat, product owner | Only if `JobScheduler` is judged insufficient for AN3 |
| I1-CI, a workflow change | Product owner | A `.github/workflows/` change needs the product owner's explicit OK and a review at the exact head |
| Staging observation and every revocation row by hand (Rollout step 4), including an encrypted-backup restore onto a second iPhone and Android device (IC-9), the first-launch `409` rate (ADR open question 3, which decides whether the account-creation follow-up comes forward) and the background re-exchange rate (open question 4) | Operator with the security seat | A manual test plan. Test-member credentials stay outside every repository |
| No other dependency | — | This repository's server slices need none: PyJWT and cryptography are already in `apps/server/pyproject.toml`. iOS background refresh and Android `JobScheduler` are system frameworks |

## 5. Decisions

These decisions were recorded on 2026-12-09. Each can be revisited before the slice it governs starts.

1. **Merge before acceptance.** Dark slices with no reachable effect may merge while ADR-0027 is `Proposed`. K1, M1, M2, A1, C1 and FL1 were named; the other dark slices (A2a, A2b, M3, FL2, FL3, R1, IO2, AN2, DK1, DK2, IO4) meet the same test. **Corrected reading:** earlier versions of this plan also listed C2, C3, C4, A3, A4, M0 and FL2 as dark, and M1 was among the named slices. C2, C3, C4, A3, A4, M0 and M1 change deployed behaviour (M1 edits Core's running token verifier, C3 adds a live Agent API route, C4 adds fields every client reads), and FL2 was dark only once its key and socket configuration were tied to the flag (it now is). The live slices (C2, C3, C4, A3, A4, M0, M1, IO1, AN1, IO3, AN3, DK3) are outside this decision and wait for acceptance. E1, FL4 and FL5, which make the flag settable or deliver it, wait for acceptance.
2. **The signing key.** The merged ADR prevails. The private key is generated on the VM, never leaves it and is never backed up. Nothing of the key goes to any secret store or vault.
3. **The client-API host.** C1 adds the field. E1's operator writes it, validated: `https` and a host equal to or under the tenant's own `server_name`. A read-back from Fleet is later hardening, not a v1 slice.
4. **The agent → Core channel.** The narrow `exchange-status` operation (C3, A4). No full heartbeat in B1.
5. **The `matrix-session` process identity.** The agent's peer check needs `matrix-session` to run under an identity no other process on the VM shares; a dedicated user ID is preferred. **Decided on 2026-12-10:** a dedicated user ID for `matrix-session`. A1 and A2a take it as configuration.
6. **The public key in Synapse's configuration.** Fleet decides how the public key is supplied. I1 reports whether the pinned Synapse accepts a file form. **Decided on 2026-12-10:** a file, if I1 confirms that the pinned Synapse accepts it. Otherwise the key is given inline. In both forms it is exactly one SubjectPublicKeyInfo P-256 `PUBLIC KEY` PEM block, checked by the generator's self-test; the file is public-only and separate, and the agent's key directory is never mounted into Synapse (FL1).
7. **E1's entry point.** An operator management command in v1, with no contract change.
8. **Room-access internals.** Extract a small shared module first (M0). No service imports another's private names.
9. **Synapse pin parity.** A parity check lives on the Fleet side, which can read this public repository.
10. **I1.** Locally first, with evidence. A CI job is a separate slice (I1-CI), reviewed like code.
11. **Fleet detail.** This repository is public. The plan describes Fleet work by interface and contract only; Fleet keeps its paths and the state of its infrastructure privately.

### Deviations from SRV-ADR-0027's text

Accepted with the ADR on 2026-12-10 and folded into its text.

- **The host's origin** (decision 3): the ADR says the host is "recorded when the tenant was provisioned". This plan has the operator record it at enablement, validated against `server_name`.
- **The problem-type registry** (K1): the ADR says the four types go in CONVENTIONS §6. §6 is Core's registry and must equal Core's enum, so they get their own section, as the Agent API's do.
- **The advertised URL** (C4): `null` also while the agent's latest report is not serving or is stale. This is stricter than the ADR: Core advertises the URL only while the agent's latest report is serving and fresh. That freshness bounds the window after the socket stops, not an edge-route outage while the socket keeps serving; in that case the edge answers locally, redacts the request and forwards the bearer to no upstream (FL3). Fleet reads the desired state from a separate read-only `Tenant.matrix_session_exchange`, so withholding the URL never withholds delivery.
- **Confirmed stopped** (C1, C3): defined as a first not-serving report received at least 15 minutes ago, with a latest report that is not serving and at most 5 minutes old and no serving one since, all timed on Core's clock at receipt, plus an audited override for a VM that is gone, which keeps the floor from the later of the flag going off and the override. The rule covers deleted tenants of the realm.
- **Sealed sign-out intent liveness and binding (`#384`, IO3 / AN3 / DK3):** `SRV-ADR-0027` remains immutable after acceptance (`docs/adr/README.md`, pinned by `test_matrix_session_contract.py`). To close the acceptance security follow-ups without rewriting the accepted record, this plan clarifies three rules for the client slices: (S1) a sealed `/sign-out` intent for an exchanged session also retains that session's own Matrix access token (and with B2, the claimed extension session's access token) — never the realm grant — until the intent completes, so step-2 `/_matrix/client/v3/logout` remains live if a second subject's realm sign-in replaces the issuer-keyed vault entry's grant; (S2) every sealed intent explicitly stores `issuer`, `subject` and `homeserver` alongside its call inputs, and replay reads those stored fields rather than inferring them from whichever vault entry is current; (S3) `IC-16(b)` adds the homeserver-binding case (an intent sealed for homeserver A never sends credentials to homeserver B, and even a mismatched `204` returned for homeserver B leaves the intent pending).

### Rulings on acceptance (2026-12-10)

1. **Live slices before acceptance:** moot, since the ADR is accepted.
2. **IO4 joins B2's gate.** iOS exchanges no `notifications` session until the notification service extension ships. IO4 leaves B1's staging gate and joins the gate of the release that adds the extension (B2).
3. **IO1 and AN1 migrate the vault at first open,** as the ADR says. They are live slices.
4. **Decisions 5 and 6** are closed above.
5. **A stable `device_id` that never reappears with another encryption identity (ADR IC-17).** Native clients encrypt end to end in v1, in confidential rooms, so a re-exchange must keep the installation's Matrix device, and a device that returns after the sweep keeps its encryption identity. I1 proves Synapse's device semantics in two ordered cases, beside IC-16's separate case, and IO3, AN3 and DK3 the client side, at B1 staging. The encryption-store and confidential crypto proofs are gated at the native confidential gate, since no B1 slice creates that store.

### Still open

1. ADR open questions: 1 and 2 are answered by I1; 3 and 4 by the staging observation (§4).
