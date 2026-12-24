# Authenticated inbox and empty Web Push wakeups

Status: Implemented; production service release remains operator-controlled

Inbox entries contain a kind, resource identifier, timestamps and read state.
Current persisted membership and resource visibility govern every page and read
mutation. Cursors bind the issuer, subject, organisation and membership, expire
after an hour, and advance through a bounded scan even when policy hides entries.
A mark-read request accepts at most 200 unique identifiers and cannot update a
second member's inbox. Moderation audit events create the affected member's entry
in the producer's transaction. Other server modules use the explicit `record`
producer after authorizing their referenced resource.

A device subscription validates its HTTPS endpoint, P-256 public point and 16-byte
auth secret. DNS answers are checked when registering and pinned again when
sending. Subscription material is sealed with the shared AES-GCM primitive under
`KODERA_NOTIFICATION_SEAL_KEY`, with row, organisation, membership, device and
version as associated data. The setting is a 32-byte application key. The API
publishes only `KODERA_PUSH_VAPID_PUBLIC_KEY`; the VAPID private key is mounted into
the dispatcher worker alone.

`PushOutbox` records only a subscription and its version. Claims use skip-locked
rows, 30-second leases and at most ten attempts. The dispatcher checks current
account, membership, organisation and workspace eligibility before sending.
Replaced/revoked subscriptions and stale leases cannot apply an old result.
404/410 revokes only the exact subscription version; 429/5xx receives a bounded
retry. A provider redirect is refused. Terminal pruning is recorded as obsolete,
without claiming successful delivery.

The provider request has an empty body and VAPID authentication. It contains no
message, title, notification identifier or resource identifier. A wakeup causes the
client to fetch its inbox over authenticated HTTPS. There is no encrypted payload
to construct for this empty-body mode. The subscription's encryption keys remain
validated and sealed for protocol compatibility.

Run the bounded worker command `python manage.py dispatch_push --settings config.settings.deploy_push_worker --key-file
/run/kodera/push-vapid.pem --subject mailto:operations@example.org --max-jobs 100`
in its separately provisioned worker process. It loads the application signing
key when a batch reaches its first Web Push job. The key is reused for that batch
only once `--subject` is valid and the key's public point matches discovery;
otherwise the next Web Push job loads it again. An unusable key or subject retries
only the Web Push jobs, within their ten attempts: APNs, FCM and UnifiedPush jobs in
the same batch are still dispatched, and the command then exits non-zero. A
deployment without Web Push subscriptions may omit `--key-file` and `--subject`;
omitting them does not restrict which transports the worker claims. The API
receives neither that file nor its contents.
No worker credential or live provider is provisioned by these source changes.

The tests inspect provider request bytes, verify VAPID signatures, exercise
current-member cursor/read boundaries and check dead-endpoint/replacement/lease
races against disposable PostgreSQL. All provider effects are owned test doubles.

## Internal native call wake classification

Status: Implemented classifier; native provider dispatch remains unprovisioned.

`call_wake.classify` admits exactly six opaque fields (`call_id`,
`organisation_id`, `channel_id`, `epoch`, `state`, `expires_at`), rejects duplicate
JSON keys and non-integral or stale times, and limits expiry to 60 seconds. It
rechecks current recipient membership, organisation state, audio-channel access
and room readiness through application service/selector ports. Confidential
channels fail closed until a device-bound MLS authority port is provisioned.
Foreground presence suppresses ringing only; `answered_elsewhere` and `ended`
remain eligible so a stale device cannot keep ringing. No caller name, title,
message or media token reaches this envelope. Reclassify at dispatch rather than
retaining an old admission. No public contract, outbox schema or provider sender
is changed by this internal classification port.

## Matrix Push Gateway (`POST /_matrix/push/v1/notify`) and native push subscriptions

Status: Implemented; live APNs/FCM provider credentials remain operator-provisioned on the isolated worker only.

`PUT /api/v1/push/subscriptions/{device_id}` accepts both Web Push (`transport="webpush"`, default)
and native mobile transports (`apns`, `fcm`, `unifiedpush`). Native tokens and UnifiedPush HTTPS
endpoints are sealed at rest with `KODERA_NOTIFICATION_SEAL_KEY` under v3 AAD binding
`(id, organisation_id, membership_id, device_id, version, platform, transport, app_id)` and indexed
by an HKDF-SHA256-separated HMAC-SHA256 `pushkey_digest` (`info="kodera.notifications.pushkey_digest.v1"`)
so raw device tokens never appear in cleartext database columns. UnifiedPush endpoints enforce the
HTTPS-only pinned public-address transport policy and reject all IP literals (including non-canonical
octal/hex/short IPv4 forms such as `127.1`, `0177.0.0.1`, `0x7f000001`, and `::ffff:10.0.0.1`).

### Outbox-backed async gateway & ADR-0003 credential isolation

`POST /_matrix/push/v1/notify` implements the Sygnal-compatible Matrix Push Gateway v1 contract:
- Fails closed (`503`, `Cache-Control: no-store`) when `KODERA_PUSH_GATEWAY_TOKEN` or
  `KODERA_NOTIFICATION_SEAL_KEY` is unset, and verifies the gateway bearer token in constant time
  (`hmac.compare_digest`). Request bodies are stream-bounded to `64 KiB` (`413` on overflow) before
  JSON parsing.
- Enforces strict `DEC-3` zero-plaintext relay: `content`, `sender`, `sender_display_name`,
  `room_name`, `room_alias`, and `tweaks` are discarded immediately. Only opaque wakeup metadata
  (`event_id`, `room_id`, `unread_count`, `priority`) is persisted in `PushOutbox` for asynchronous
  delivery by `dispatch_push`.
- Resolves native subscriptions by blinded `(pushkey_digest, app_id)` (capped at 16 candidate rows
  per device, optionally scoped by `devices[].data.organisation_id`), verifies live eligibility,
  suppresses enqueue during active web/desktop `PresenceLease` without rejecting the pusher, skips
  transiently unavailable organisations without rejecting, and returns exact Sygnal
  `{"rejected": [...]}` only for unknown, revoked, or definitively ended/banned/kicked subscriptions.
  Database errors propagate as `503` so Synapse retries cleanly rather than losing notifications.
- Emits structured, zero-PII operational logs (`devices`, `enqueued`, `suppressed`, `transient`,
  `rejected` counts only — never pushkeys, tokens, room names, or user identifiers).

### Isolated worker delivery (`dispatch_push`)

`apps/notifications/providers.py`, `apps/notifications/dispatcher.py`, and
`config/settings/deploy_push_worker.py` are excluded from the customer-facing API container image
(`.dockerignore` + `test_development_boundary.py`). Run the worker with
`DJANGO_SETTINGS_MODULE=config.settings.deploy_push_worker`, which admits the worker-only provider
selectors while `config.settings.deploy` continues to refuse APNs and FCM credentials at startup.
Only the separately provisioned `dispatch_push` worker loads native provider credentials via
`providers.load_provider_registry_from_env()`:
- APNs (optional, all-or-none): `KODERA_APNS_KEY_FILE` (`.p8` P-256 key, bounded `<= 16 KiB`),
  `KODERA_APNS_KEY_ID`, `KODERA_APNS_TEAM_ID`. Uses a persistent HTTP/2 `httpx.Client` with bounded
  `16 KiB` streaming response reads, cached ES256 JWTs (invalidated on `403 ExpiredProviderToken`),
  `apns-push-type: alert` + `aps.alert.loc-key = "push.new_message"` + `mutable-content: 1` (plus
  optional `badge`) when `event_id` is present (triggering `UNNotificationServiceExtension` with
  zero plaintext), and `apns-push-type: background` + `apns-priority: 5` + strictly
  `aps: {"content-available": 1}` (no `badge` or `alert`) when `event_id` is absent.
  **Cross-lane rollout note:** the iOS app bundle (`A4.3b` / `IO4`) ships localized EN/FR
  `"push.new_message"` and `"push.new_confidential_message"` keys in both
  `apps/ios/App/Resources/Localizable.xcstrings` and
  `apps/ios/NotificationService/Resources/Localizable.xcstrings`; verify the deployed iOS build
  includes `IO4` before enabling live APNs credentials in production.
- FCM HTTP v1 (optional): `KODERA_FCM_SERVICE_ACCOUNT_FILE` (bounded `<= 32 KiB`). Exchanges cached
  RS256 OAuth2 tokens outside the cache lock (invalidated on HTTP `401`), sends strictly data-only
  messages (no `notification` block), and classifies `dead` only on explicit structured
  `error.details[].errorCode == "UNREGISTERED"`.
- UnifiedPush: always enabled via SSRF-pinned `apps.media.outbound.request(..., pool="push")`.
- Permanent provider rejections (`dead`) durably revoke exact `(pk, version)` subscriptions and
  rotate `version` so subsequent Synapse calls immediately observe the revocation and receive the
  pushkey in `rejected`.

### Synapse deployment topology & reverse-proxy authentication

Matrix Synapse's built-in `HttpPusher` does not attach custom `Authorization` headers natively.
Deploy Synapse behind a local internal reverse proxy (or egress sidecar) that:
1. Receives Synapse's `POST /_matrix/push/v1/notify` over loopback / private mesh.
2. Injects `Authorization: Bearer <KODERA_PUSH_GATEWAY_TOKEN>` before forwarding over TLS to Core.
3. Configures Synapse `ip_range_whitelist` (or internal gateway hostname allowlist) strictly for the
   dedicated push-gateway proxy endpoint while keeping `push.include_content: false` enforced.

### `DEC-3` opaque metadata classification

`event_id`, `room_id`, and `unread_count` are opaque routing/deduplication tokens required by Matrix
`event_id_only` wakeups and never carry message text, sender display names, room titles, or room
aliases. On-device notification extensions (`IO4`) and Android background handlers resolve generic
confidential copy locally for encrypted/confidential rooms without touching any vault key.
