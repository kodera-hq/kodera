# Operator schedule

**Status:** Active · **Owner:** API seat

These operator runs are one-shot commands: invitation mails, message deliveries, and the realm
deliveries (revocation included). Nothing in Core or Fleet ran them on a schedule, so a removed
member stayed enabled in the realm until someone ran `run_realm_deliveries --once` by hand.
`manage.py run_operator_schedule` is the one supported process that runs them periodically. It
replaces hand-made timer units that call each `--once` command.

## 1. What a pass runs

Each pass runs these steps in order, with the exact arguments shown (steps 10 and 11 are in-process reconcilers invoked directly by `run_operator_schedule` without CLI flags):

| # | Run | Spec |
|---|---|---|
| 1 | `run_realm_deliveries --once`: access off and on (revocation), then the invitees' accounts | MEMBERSHIP_LIFECYCLE.md §6.1, INVITATIONS.md §4 |
| 2 | `send_invitations --once` | INVITATIONS.md §4 |
| 3 | `send_support_tickets --once` | SUPPORT_TICKETS.md §6 |
| 4 | `reap_inactive_freemium_workspaces --once --budget-s 10` | Shared freemium lifecycle below |
| 5 | `run_ops_webhooks --once --budget-s 10` | Aggregate operations notifications below |
| 6 | `run_deliveries --once --budget-s 20` | OUTBOX_MAIL_SENDER.md §7.5 |
| 7 | `dispatch_reminders --once --budget-s 10` | Personal reminders below |
| 8 | `dispatch_scheduled_messages --once --budget-s 10 --skip-unconfigured` | Send Later scheduled messages below |
| 9 | `purge_idempotency --once` | Replay-store expiry (IDEMPOTENCY_REPLAY.md §2.7) |
| 10 | `converge_vip_entitlement_windows` | In-process reconciler (`apps/billing/vip_connect.py`, up to 100 expired VIP windows) |
| 11 | `converge_sovereign_warm_pool` | In-process reconciler (`apps/billing/sovereign_settlement.py`, Sovereign warm-pool cells) |

- The order is deliberate. Revocation has a minute (MEMBERSHIP_LIFECYCLE.md §6.1.8), so the realm
  goes first, and within it the access deliveries come before the invitees' accounts; the access
  pass is bounded by `RUN_BOUND_S` (§6.1.9). A mail that run 2 or 3 enqueues is sent by run 6 in
  the same pass.
- The mail run claims nothing new after 20 s, so it lasts at most 20 s plus one send's timeout
  (30 s). A slow but reachable relay (up to 50 sends of 30 s each) can therefore not hold back the
  next pass's revocation by more than that. What it leaves is claimed first by the next pass.
- A run that refuses or fails is logged with its name. For a refusal, the log also carries the
  command's own message. For a crash, it carries the exception class only, never the message.
  The pass then continues with the next run, so a mail relay outage never holds back a
  revocation.
- Each run prints its line of counts, prefixed by its name. The pass then prints
  `pass N ok=… failed=… at=<UTC time>`, for example `at=current baselineT10:15:00Z`.
- Each run is safe to overlap with another copy of itself (skip-locked claims; the realm run takes
  its own run lock), so a second process, or a hand-run `--once`, does no harm.

## 2. Running it

```bash
python manage.py run_operator_schedule --interval 60 --settings=config.settings.deploy_operator
```

- **Environment.** The operator profile's environment, with every run's own settings:
  - SMTP and the outbox seal key;
  - the contact seal key and `KODERA_INVITATION_LINK`;
  - `KODERA_SUPPORT_MAILBOX`;
  - `KODERA_REALM_WORKER_SECRET_DIR` and the two Keycloak origins.

  A run whose settings are missing refuses on every pass and is logged. The other runs still go.
- **Interval.** `--interval` sets the seconds between pass starts, from 10 to 3600. Use 60, the
  minute that MEMBERSHIP_LIFECYCLE.md §6.1.8 asks for revocation. A pass that takes longer than
  the interval is followed at once by the next.
- **Stopping.** The process stops after the run in progress on SIGTERM or SIGINT. `--passes N`
  stops it after N passes (tests, a manual catch-up).
- **Release playbook.** Run one long-lived service per Core environment, under the operator
  image and profile, with `Restart=always` (or a container `restart: unless-stopped`). Do not
  add one timer per command. Alert on `failed=` greater than 0 for several passes in a row, and
  on no `pass` line for more than a few intervals: the `at=` time is what a staleness or
  `absent()` alert reads, and it also catches a stuck pass.
- **Two units instead (staging).** A host may keep the realm worker's secrets and the SMTP
  route in different containers: the realm worker's secret can take over any account of its
  realm, and the SMTP route can mail anyone. It then runs two units, each every minute:
  - the realm unit runs `run_realm_deliveries --once` on the realm network, with no SMTP. With
    `KODERA_REALM_SETUP_REDIRECT` set, it also needs `KODERA_MAIL_LINK_ORIGINS`, which the
    setting is checked against when the settings load;
  - the mail unit runs `send_invitations --once`, then `run_deliveries --once --budget-s 20`, on
    the mail network, with no realm secret. Once Fleet adds it (SUPPORT_TICKETS.md §6, not yet on
    staging), `send_support_tickets --once` runs last in that unit, so that its refusal (no
    mailbox set) never stops the invitations from being delivered; a ticket mail it enqueues
    leaves on the next minute's run.

  What §1's order is for still holds: mail never delays a revocation, because the units are
  independent and the mail run stops claiming after 20 s. The order itself does not. The
  invitation mail can leave before the realm unit has created the account and had Keycloak send
  the set-up mail, so the invitation's copy must not assume the set-up mail came first.

  A bare `--once` command prints no `pass` line, so the alerts above do not apply there. Alert
  instead on each unit's own result (failed for several runs in a row) and on its timer's last
  trigger (staleness).

## 3. Out of scope

- Billing mails (`send_order_confirmations`) and the discovery quota clean-up are not in the pass.
  They keep their own cadence.
- Push delivery (`manage.py dispatch_push`) is deliberately excluded from `run_operator_schedule`
  and runs in its own isolated non-root container (`apps/server/Dockerfile.push_worker` under
  `config.settings.deploy_push_worker`) so VAPID private keys and APNs/FCM credentials never share
  a process or container with realm-worker or SMTP secrets (ADR-0003).
- This is not the worker (`python -m worker`). Jobs are leased and run there. Outbox deliveries
  are not jobs (ADR-0004).

## 4. Acceptance

`tests/test_operator_schedule.py` checks:

- a pass runs the three runs once, in order: the realm first, the mail run with its budget;
- the connection is closed after each run;
- a refused run does not hold back the next;
- a crash is logged by its class only;
- each run's lines are printed under its name;
- a stop request ends the pass before the next run;
- the bounds of `--interval` and `--passes` are refused;
- `--passes` bounds the loop, and each pass line carries its time.

`tests/test_outbox_mail_sender.py` checks that a run whose budget is spent claims nothing new
(`spent_budget_stops_run`, owned by the `run-ignores-its-budget` mutant).

## Personal reminders and Send Later dispatchers

`dispatch_reminders` (`apps/notifications/reminder_dispatcher.py`) and
`dispatch_scheduled_messages` (`apps/workspaces/scheduled_dispatcher.py`) run in each
`run_operator_schedule` pass after `run_deliveries`, each bounded to a 10-second wall-clock
budget (`--budget-s 10`).

- **Shared CLI contract.** Both commands require `deploy_operator`, accept `--once` (required),
  `--organisation <UUID>` (optional tenant filter), `--max-jobs 1..100` (default `25`), and
  `--budget-s 1..300`, claim due rows with `SELECT FOR UPDATE SKIP LOCKED` under short leases, and
  emit a JSON summary line to stdout on drain runs (with one plaintext exception:
  `dispatch_scheduled_messages --skip-unconfigured` when unconfigured, below).
- **Durable retry backoff.** Transient delivery failures persist `retry_after` and increment
  `retry_attempts` on each row before releasing its lease, stopping retries once the attempt cap
  is reached so failing rows never head-of-line block healthy reminders or scheduled messages in
  subsequent passes.
- **Database failure after a send.** If Matrix accepted a scheduled message but a transient database
  error (`OperationalError`, `InterfaceError`) loses the commit, the row returns to `pending` with
  its `matrix_event_id` and backoff, outside the attempt cap. Once the backoff has passed, the next
  pass rechecks authority and commits `delivered` without sending again, or redacts the event if
  authority was revoked. Until then the author cannot edit or cancel it (`409`). An expired lease on
  such a row does not count toward the cap either. Any other post-send error still refuses the
  message and redacts the event.
- **Erasure while a commit is outstanding.** Core purge deletes scheduled messages, and with them
  the only record of an event that still has to be redacted:
  - If an organisation or account erasure cutoff already exists when the row would return to
    `pending`, the row becomes `obsolete` and its event is redacted at once.
  - If the cutoff arrives during the backoff, the next `dispatch_scheduled_messages` run claims the
    row ahead of all other work and ignores `retry_after`.
  - `privacy_purge_core` and `privacy_purge_account_core` refuse to run before `purge_not_before`,
    but they do not check for outstanding events. Between the cutoff and Core purge, run
    `dispatch_scheduled_messages` with a configured Matrix transport until it reports `obsoleted`
    as `0`, at least 60 seconds after the cutoff so that an abandoned lease has expired. The
    periodic pass does this when the time between cutoff and purge spans a few passes.
  - Redaction is attempted once. `redacted_compensating` counts only redactions the homeserver
    accepted; a failed or skipped one is logged as `compensating_scheduled_redaction_failed` or
    `compensating_scheduled_redaction_skipped`, and an operator must redact that event by hand.
- **Delivery-time revalidation.** Both dispatchers recheck active membership, account erasure,
  channel confidentiality boundaries, and workspace/partner access policies immediately before
  firing; confidential or erased targets refuse delivery fail-closed.
- **Optional Matrix replay transport (`--skip-unconfigured`).** `dispatch_scheduled_messages`
  requires either `KODERA_SYNAPSE_URL` + `KODERA_SYNAPSE_ADMIN_TOKEN` or
  `KODERA_MATRIX_REPLAY_TRANSPORT_FACTORY`. Inside `run_operator_schedule`, `--skip-unconfigured`
  prints the plaintext line `dispatch_scheduled_messages skipped=unconfigured` and exits `0`
  without delivering scheduled messages when no replay transport is configured, so operator hosts
  without Matrix replay credentials do not alert `failed=1` on every pass. Operators expecting
  Send Later delivery should monitor `skipped=unconfigured` separately from command failures.
  Standalone invocations without `--skip-unconfigured` fail closed with `CommandError`.

## Workspace lifecycle and operations notifications

Owner deletion is queued atomically by the customer API. After a 24-hour cooling-off
window, the operator reauthorizes the request and closes the organisation;
the initiating principal can replay the same key and poll its journal after cutoff. Account
deletion and exports retain their existing HTTP availability holds. Initial admission omits
`Idempotency-Replayed`; replay sends `true`, as required by the unchanged API contract. Community is protected.
Cutoff records `privacy.erasure_cutoff` with a `system` actor and an explicit, non-null actor label. Its metadata contains no personal data. The bounded
audit action wire schema and shared contract compatibility registry are unchanged.
Non-terminal orders and subscriptions, draft/issued/overdue invoices, boosts, hosting credit,
VIP entitlements, active enterprise purchase orders (including countersigned orders without an invoice),
pending marketplace purchases and unsettled creator balances block owner
deletion. Shared freemium Core purge retires the organisation, reservation and tenant slugs to a
deterministic tombstone; dedicated names remain reserved.

Authenticated document, upload, structure and membership writes, scoped workspace reads and
authorized Matrix room events update an activity row at most once per hour. Global device
presence never refreshes unrelated workspaces. The reaper selects
only active shared `freemium_pme` workspaces, excludes community and qualifying
commercial obligations or statutory holds, and warns active owners after 23 inactive days using the sealed
mail outbox. Warning and cutoff thresholds include the one-hour activity coalescing margin.
Purge requires 30 inactive days plus that margin and at least seven days since one active owner
warning succeeded. A bounced co-owner never restarts a cycle with a successful delivery.
New activity resets the warning cycle. Each invocation bounds both candidates and erasure
resumptions with `--limit`; owner-requested erasures resume in the same pass.

Provider absence remains independently verified. The configured media gateway sweeps even an
empty attachment prefix; uploads require a qualified drain verifier. The shared Synapse adapter
binds the configured community issuer and at most 50 immutable channel identifiers, persists room
IDs before deleting aliases, submits asynchronous room purge, and requires actual room absence
and a blocked room before recording a receipt. HTTP runs outside receipt row locks. Dedicated
homeservers, federated partner rooms, private-volume replicas and identity providers require
qualified operator adapters in `KODERA_WORKSPACE_ERASURE_ADAPTERS`; missing evidence remains a
visible hold and never becomes a completion receipt. Core purge and name release can complete
while external evidence is held. Warning delivery configuration failures do not prevent other
erasures from resuming.

`KODERA_OPS_DISCORD_WEBHOOK_URL` is optional and loaded only by `deploy_operator`. It accepts
only Discord HTTPS webhook URLs without query strings, fragments or userinfo. The API stores
aggregate events without the URL or credentials. Payloads contain identifiers, tier, shared-realm
flag and optional counts. At ten freemium creations within an hour, a deduplicated
hourly burst alert is queued. The worker uses the pinned outbound transport, disables mentions,
leases rows before HTTP, and retries network failures, 429 and server errors with bounded
backoff, failing after ten attempts. A destination throttle defers pending events without
spending their retry attempts. An unconfigured URL leaves pending rows intact.

Lifecycle work and operational webhooks each receive a ten-second wall-clock budget.
Owner deletion is queue-only in the API; the operator waits 24 hours and rechecks
current owner, identity, workspace protection and commercial obligations before
cutoff. An inactivity warning counts only after outbox `succeeded` (the mail
sender's delivered terminal state) and its finished time is at least seven days old.
A cycle restarts only when all its notices failed, or activity resumes. Matrix rooms with unresolved
identities or unqualified federation history remain held after Core purge; an alias
404 never proves room absence.

The operator reads `KODERA_GOVERNANCE_AUTHORITY_CONFIGURED` as the deployment assertion
that live Matrix authority callbacks are configured. Automatic inactivity cutoff holds any
workspace with Matrix channels when that assertion is absent: internal-room deployments allow
clients without Core callbacks, so an old Core clock alone cannot prove inactivity. The Console
also reports successful Matrix sync through authenticated workspace reads, independently of that
optional callback. Shared-homeserver callbacks attribute activity through the trusted channel
policy UUID to its workspace, rather than to the credential's workspace. Room-access grants send
the same channel binding after checking membership and trusted policy.

Queued owner deletion preserves local document buffers and vault records throughout cooling off.
Confirmed cutoff (`running` in the public API), retention or completion retires only the target
organisation's document databases, encrypted records and keys; sibling organisations survive.
Final admission refusals use the standard 24-hour replay store. The client uses a fresh key after
a final 4xx, retaining its key for network errors, 5xx, 408 and 429 retries.

Before adopting an alias-resolved Matrix room, erasure verifies the provisioning account's create
event and its signed-in account identity, and the trusted policy's channel UUID. Alias rebound,
unowned rooms and missing policy bindings hold the journal before destructive calls. The operator
image can load and run lifecycle commands without the optional tenant-agent package; remote Matrix
verification remains held when that adapter is unavailable. Object proof verification forwards the
same operator deadline to every deletion and prefix sweep.
