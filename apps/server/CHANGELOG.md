# Server changelog

Status: Active

## Unreleased

- A first owner's claim on a dedicated-realm organisation now records, in the claim's own
  transaction, a member set listing the owner active (reason `owner_claimed`, ADR-0027 IC-4).
  The organisation's agent receives it like any other set, whether it was enrolled before the
  claim or after. Shared-realm organisations and the canonical community record nothing new. The
  claim's column role in `dev/accept_owner_claim_consume_http.py` gains exactly the engine columns
  the emitter reads and writes; `core/db/api_writer_role.py` is unchanged, and there is no
  migration.
- Organisation object erasure now requires `s3:ListBucket` scoped to
  `organisations/<org>/attachments/`, in addition to object deletion and absence verification.
  Grant this permission to the media worker credential before upgrading; erasures remain held
  until listing succeeds. Account erasure keeps its individual-key scope. Periodic orphan
  reconciliation is tracked in [kodera#253](https://github.com/kodera-hq/kodera/issues/253).
- API body admission reserves half of each gthread worker for bodyless requests, with a
  10-second absolute body-read deadline, a 1 MiB limit and immediate capacity refusal.
