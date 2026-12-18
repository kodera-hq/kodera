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

Run the bounded worker command `python manage.py dispatch_push --settings config.settings.deploy --key-file
/run/kodera/push-vapid.pem --subject mailto:operations@example.org --max-jobs 100`
in its separately provisioned worker process. It reloads the application signing
key for each claimed job and requires its public point to match discovery. The
API receives neither that file nor its contents. No worker credential or live
provider is provisioned by these source changes.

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

Status: Implemented; live APNs/FCM provider credentials remain operator-provisioned outside the repository.

`PUT /api/v1/push/subscriptions/{device_id}` accepts both Web Push (`transport="webpush"`, default)
and native mobile transports (`apns`, `fcm`, `unifiedpush`). Native tokens and UnifiedPush HTTPS
endpoints are sealed at rest with `KODERA_NOTIFICATION_SEAL_KEY` under v3 AAD binding
`(id, organisation_id, membership_id, device_id, version, platform, transport, app_id)` and indexed
by a keyed HMAC-SHA256 `pushkey_digest` so raw device tokens never appear in cleartext database
columns. UnifiedPush endpoints enforce the same HTTPS-only public-address pinned transport policy
as Web Push.

`POST /_matrix/push/v1/notify` implements the Sygnal-compatible Matrix Push Gateway v1 contract:
- Fails closed (`503`) when `KODERA_PUSH_GATEWAY_TOKEN` or `KODERA_NOTIFICATION_SEAL_KEY` is unset,
  and authenticates the gateway bearer token in constant time (`hmac.compare_digest`).
- Enforces strict `DEC-3` zero-plaintext relay: `content`, `sender`, `sender_display_name`,
  `room_name`, `room_alias`, and `tweaks` are discarded before provider dispatch. Wire payloads to
  APNs, FCM, and UnifiedPush carry only opaque wakeup metadata (`event_id`, `room_id`, `unread`,
  generic `mutable-content: 1` / `content-available: 1` for APNs, or data-only wakeups for FCM
  and UnifiedPush).
- Resolves subscriptions by blinded `(pushkey_digest, app_id)`, verifies live account, membership,
  organisation, workspace, and restriction eligibility, suppresses delivery during active web/desktop
  foreground presence leases without rejecting the pusher, durably revokes exact subscription
  versions upon permanent provider rejection (`410`/`Unregistered`/`BadDeviceToken`), and returns
  exact Sygnal `{"rejected": [...]}` payloads for unknown, revoked, ineligible, or dead pushkeys.
