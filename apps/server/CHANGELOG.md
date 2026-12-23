# Server changelog

Status: Active

## Unreleased

- Core API 0.79.0 lets every active member block another member of their workspace, list their own
  blocks and unblock (`GET`/`POST /api/v1/organisations/{organisation_id}/workspace/blocks`,
  `DELETE .../workspace/blocks/{membership_id}`). A block is private to the member who made it:
  clients hide the blocked member's content by `membershipId` or `matrixUserId`, and the audit log
  never names the blocked member. Push wakeups carry no sender, so Core cannot suppress them for a
  blocked member; clients filter after they sync.
  **Upgrade step:** apply workspaces migration `0027_workspace_user_blocks` (one new table, no change
  to existing columns) and grant `kodera_api` `SELECT`, `INSERT` and `DELETE` on
  `workspaces_workspaceuserblock` before serving this release.

- Core API 0.78.0 (`contract:breaking` closed-enum response expansion) adds `reminder` to
  `Notification.kind` (`mention`, `invitation`, `moderation`, `document`, `reminder`), aligning the
  OpenAPI contract with `PersonalReminder` inbox notifications emitted by `reminder_dispatcher` and
  enforcing schema-to-model enum parity in server contract tests. Strict pre-0.78 consumers that
  reject unknown `Notification.kind` values should update to 0.78.0.

- Core API 0.77.0 adds the outbox-backed Sygnal-compatible Matrix Push Gateway
  (`POST /_matrix/push/v1/notify`, contract operation `receiveMatrixPushNotify`, security scheme
  `pushGatewayBearer`) and sealed native mobile push subscriptions (`apns`, `fcm`, `unifiedpush`)
  on `PUT /api/v1/push/subscriptions/{device_id}` while keeping 100% backward compatibility with
  existing Web Push (`webpush`) subscriptions. The push gateway fails closed (`503`,
  `Cache-Control: no-store`) when `KODERA_PUSH_GATEWAY_TOKEN` or `KODERA_NOTIFICATION_SEAL_KEY` is
  unconfigured, verifies the gateway bearer token in constant time (`401` on mismatch), enforces a
  `64 KiB` streaming body limit (`413` on overflow), strips every plaintext/sender/room-name field
  (`DEC-3` zero-plaintext invariant), resolves native subscriptions via HKDF-SHA256-separated
  HMAC-SHA256 `pushkey_digest` (capped at 16 candidates per device with optional `organisation_id`
  filtering), enforces foreground presence suppression and definitive-vs-transient eligibility,
  enqueues opaque wakeup metadata into `PushOutbox` for asynchronous delivery by the isolated
  `dispatch_push` worker running with `DJANGO_SETTINGS_MODULE=config.settings.deploy_push_worker`
  (keeping `providers.py`, `dispatcher.py`, `deploy_push_worker.py`, and all APNs/FCM credentials
  out of the API container image per ADR-0003), and returns exact Sygnal `{"rejected": [...]}`
  payloads. Worker adapters (`Http2ApnsSender` over persistent `httpx[http2]`, `HttpFcmSender`, and
  SSRF-pinned `HttpUnifiedPushSender`) are wired via `load_provider_registry_from_env()` in
  `dispatch_push`.
  **Upgrade step:** apply notifications migrations `0005_native_push_subscriptions` (persistent
  `DEFAULT` columns for rolling-deploy compatibility) and `0006_native_push_indexes` (concurrent
  lookup and active-event deduplication indexes) and update `kodera_api` column grants (`transport`,
  `app_id`, `pushkey_digest` on `notifications_pushsubscription`) before serving this release.

- Core API 0.76.0 adds per-channel `can_invite` on `WorkspaceChannel` and workspace-level caller
  capabilities (`can_invite`, `can_create_channel`, `can_manage_workspace`, omitted while
  `not_initialised`) on `getWorkspace` (`GET /api/v1/organisations/{organisation_id}/workspace`).
  Each capability is computed with zero extra per-channel database queries by the single pure
  evaluator module (`apps/workspaces/capabilities.py`) shared with `createWorkspaceInviteLink`,
  `createChannel`, and workspace administration. Every capability fails closed when restricted,
  inactive, or ineligible for the caller's lane/realm; `invites_paused` and archived channel
  lifecycles disable `can_invite` only, while `can_create_channel` and `can_manage_workspace`
  remain governed by role, active organisation state, and direct tenant access. No schema migration
  is required.

- Core API 0.75.0 adds `resolveAbuseReportSenders`
  (`POST /api/v1/organisations/{organisation_id}/workspace/reports/resolve-senders`), a
  current-authority read scoped to `workspace_report:create` that maps up to 50 Matrix user IDs in
  a visible channel to canonical Core membership UUIDs using the shared authoritative tenant domain
  and channel-visibility resolver (`apps/workspaces/matrix_senders.py`). Foreign-domain, malformed,
  inactive, and non-visible senders are silently omitted with zero private member facts disclosed,
  staff and AI/service tokens are refused `403`, and responses carry `Cache-Control: no-store`.
  Confidential room discovery (`GET .../confidential/rooms/{room_id}/discovery`) now validates its
  strict `deviceId` query parameter before invoking `services.discover`. No schema migration is
  required.

- Operators enable, disable and override the stop of a tenant's native session exchange with
  `manage.py matrix_session_exchange enable|disable|override-stop --staff-identity <id> --tenant
  <id>` under `--settings config.settings.job_queue` (SRV-ADR-0027). Each action needs a current
  `staff_operator` grant for the staff identity and is audited; `enable` validates
  `--client-api-host` against `KODERA_MATRIX_DOMAIN_SUFFIX`, now read by the operator and job-queue
  profiles, and `override-stop` records a `--reason`. The operator module is omitted from the API
  runtime image. **Upgrade step:** apply tenancy migrations `0010_exchange_stop_override`
  and `0011_exchange_insert_guard` before serving this release, since exchange status reports
  select the override column and call its clear function. Migration `0010` adds the three nullable
  stop-override columns, a `BEFORE INSERT` trigger refusing a tenant created already overridden,
  and the `SECURITY DEFINER` function `public.tenancy_clear_exchange_stop_override`, executable only
  by `kodera_api`, which `configure_api_role` grants; voiding an override through it also resets
  the recorded stop interval. Migration `0011` adds a companion `BEFORE INSERT` trigger refusing a
  tenant created with non-default `matrix_session_exchange`, host, disablement, receipt, or sweep
  status columns.

- Core API 0.74.0 adds read-only `Tenant.matrix_session_exchange` and
  `Tenant.matrix_session_exchange_url` to both tenant reads. The boolean immediately reflects
  the stored flag, allowing Fleet to bootstrap delivery. The URL stays null until the tenant
  is eligible, its organisation has a recorded member set, its validated host is recorded,
  and the latest serving report is at most 300 seconds old. No schema migration is required;
  apply the existing tenancy migrations 0008 and 0009 before serving this release.

- Agent API 0.14.0 accepts tenant-bound session exchange reports at
  `POST /agent/v1/exchange-status`. Core timestamps the latest report and the first stop
  after disablement. Operators can run `manage.py tenant_status list --sweep-failing`
  to find tenants whose latest report indicates a failed sweep. Apply tenancy migration
  0009 before serving this release. It adds the two sweep columns and grants the existing
  `kodera_api` role update access to the five report columns.

- A first owner's claim on a dedicated-realm organisation now records, in the claim's own
  transaction, a member set listing the owner active (reason `owner_claimed`, ADR-0027 IC-4).
  The organisation's agent receives it like any other set, whether it was enrolled before the
  claim or after. Shared-realm organisations and the canonical community record nothing new. The
  claim's column role in `dev/accept_owner_claim_consume_http.py` gains exactly the engine columns
  the emitter reads and writes; `core/db/api_writer_role.py` is unchanged, and there is no
  migration. **Upgrade step:** a consume role provisioned before this release lacks those columns
  and `orgs_organisation.shared_realm` and `is_default_community`, so its next claim fails with
  `500` and rolls back. Before serving this release, run
  `apply_consume_role_grants(cursor, role, database)` from that module on the existing role (its
  grants are additive, idempotent and per-role; it does not recreate the role), then
  `assert_consume_role_policy`. That role is the claim's own exact column-scoped role:
  `consumeOwnerClaim` never runs as `kodera_api` (`configure_api_role`), which holds no grant on
  `orgs_ownerclaim` or `orgs_ownerbinding`; do not run `apply_consume_role_grants` on
  `kodera_api`. The helper no longer revokes anything database-wide: revoking `CREATE` and `TEMP`
  on the database from `PUBLIC` is a separate prerequisite, done by `install_consume_role` on a
  database it provisions and checked by `assert_consume_role_policy`, which refuses the role
  until it holds. A head or agent credential row held by another transaction (an agent's pull,
  an uncommitted head update), or a missing head another transaction is creating, now fails the
  claim fast with the non-stored `503` and `Retry-After` instead of waiting until
  `statement_timeout`; FIRST_OWNER_BOOTSTRAP.md §§8.3 and 8.6 name the set.
- Organisation object erasure now requires `s3:ListBucket` scoped to
  `organisations/<org>/attachments/`, in addition to object deletion and absence verification.
  Grant this permission to the media worker credential before upgrading; erasures remain held
  until listing succeeds. Account erasure keeps its individual-key scope. Periodic orphan
  reconciliation is tracked in [kodera#253](https://github.com/kodera-hq/kodera/issues/253).
- API body admission reserves half of each gthread worker for bodyless requests, with a
  10-second absolute body-read deadline, a 1 MiB limit and immediate capacity refusal.
