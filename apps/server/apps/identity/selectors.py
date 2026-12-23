"""Person-bound identity reads; no contact-based linking or lazy result escape.

The customer reads see customer identities only. A staff identity, which has no organisation,
is read by the staff readers at the end of this module and by nothing else
(docs/specs/STAFF_IDENTITY.md §3).
"""

from collections.abc import Collection
from dataclasses import dataclass
from uuid import UUID

from django.db import connection
from django.db.backends.base.base import BaseDatabaseWrapper
from django.db.models.functions import Lower

from .models import STAFF_REALM, Identity, User


@dataclass(frozen=True, slots=True, repr=False)
class PersonSnapshot:
    id: UUID
    email: str
    display_name: str | None


@dataclass(frozen=True, slots=True, repr=False)
class IdentitySnapshot:
    id: UUID
    organisation_id: UUID
    issuer: str
    realm: str
    subject: str
    email: str


def _snapshot(identity: Identity) -> IdentitySnapshot:
    organisation_id = identity.organisation_id
    if organisation_id is None:
        # The customer reads filter staff identities out; reaching one here is a defect.
        raise ValueError("a staff identity is not a customer identity")
    return IdentitySnapshot(
        identity.id,
        organisation_id,
        identity.issuer,
        identity.realm,
        identity.subject,
        identity.email,
    )


def is_storable_subject(subject: object) -> bool:
    """Whether `subject` could be stored at all, mirroring `identity_subject_valid`.

    The database check is `^[\\x21-\\x7e]{1,255}$`, printable ASCII. A value outside it can
    match no identity, and a NUL byte cannot even be sent as a query parameter, so a reader
    refuses it as an unknown principal before it touches the database.
    """
    return (
        isinstance(subject, str)
        and 1 <= len(subject) <= 255
        and all("\x21" <= character <= "\x7e" for character in subject)
    )


def current_identity(
    *, issuer: str, subject: str
) -> tuple[PersonSnapshot, IdentitySnapshot] | None:
    identity = (
        Identity.objects.select_related("user")
        .filter(
            issuer=issuer,
            subject=subject,
            organisation__isnull=False,
            enabled=True,
            deleted_at__isnull=True,
            user__enabled=True,
            user__deleted_at__isnull=True,
        )
        .order_by("-organisation__is_default_community", "id")
        .first()
    )
    if identity is None:
        return None
    user = identity.user
    return PersonSnapshot(user.id, user.email, user.display_name), _snapshot(identity)


def current_identity_for_organisation(
    *, organisation_id: UUID, issuer: str, subject: str
) -> tuple[PersonSnapshot, IdentitySnapshot] | None:
    identity = (
        Identity.objects.select_related("user")
        .filter(
            organisation_id=organisation_id,
            issuer=issuer,
            subject=subject,
            enabled=True,
            deleted_at__isnull=True,
            user__enabled=True,
            user__deleted_at__isnull=True,
        )
        .first()
    )
    if identity is None:
        return None
    user = identity.user
    return PersonSnapshot(user.id, user.email, user.display_name), _snapshot(identity)


def current_identities(
    *, issuer: str, subject: str
) -> tuple[tuple[PersonSnapshot, IdentitySnapshot], ...]:
    rows = (
        Identity.objects.select_related("user")
        .filter(
            issuer=issuer,
            subject=subject,
            organisation__isnull=False,
            enabled=True,
            deleted_at__isnull=True,
            user__enabled=True,
            user__deleted_at__isnull=True,
        )
        .order_by("-organisation__is_default_community", "id")
    )
    return tuple(
        (
            PersonSnapshot(identity.user.id, identity.user.email, identity.user.display_name),
            _snapshot(identity),
        )
        for identity in rows
    )


def current_identity_by_id(*, identity_id: UUID) -> tuple[PersonSnapshot, IdentitySnapshot] | None:
    identity = (
        Identity.objects.select_related("user")
        .filter(
            id=identity_id,
            organisation__isnull=False,
            enabled=True,
            deleted_at__isnull=True,
            user__enabled=True,
            user__deleted_at__isnull=True,
        )
        .first()
    )
    if identity is None:
        return None
    user = identity.user
    return PersonSnapshot(user.id, user.email, user.display_name), _snapshot(identity)


def person_identities(*, user_id: UUID, visible_only: bool = False) -> tuple[IdentitySnapshot, ...]:
    rows = Identity.objects.filter(
        user_id=user_id,
        organisation__isnull=False,
        enabled=True,
        deleted_at__isnull=True,
    )
    if visible_only:
        rows = rows.filter(organisation__deleted_at__isnull=True)
    return tuple(_snapshot(identity) for identity in rows.order_by("id"))


def realm_identities(
    *, user_id: UUID, organisation_id: UUID, usable_only: bool = False
) -> tuple[IdentitySnapshot, ...]:
    """The identities of the person in the organisation's realm (MEMBERSHIP_LIFECYCLE.md §6.1.1):
    every one for turning access off, disabled and soft-deleted rows included, since a row keeps
    its realm user; only enabled, undeleted ones for turning it on."""
    rows = Identity.objects.filter(user_id=user_id, organisation_id=organisation_id)
    if usable_only:
        rows = rows.filter(enabled=True, deleted_at__isnull=True)
    return tuple(_snapshot(identity) for identity in rows.order_by("id"))


def realm_subjects(*, organisation_id: UUID) -> tuple[tuple[UUID, str, bool], ...]:
    """Every identity row of the organisation's realm as (user, subject, usable): disabled and
    soft-deleted rows included, since a row keeps its subject; usable is enabled and not deleted.
    Pseudonymous; read by the engine member sets to name every leaver (ADR-0016)."""
    return tuple(
        (user_id, subject, enabled and deleted_at is None)
        for user_id, subject, enabled, deleted_at in Identity.objects.filter(
            organisation_id=organisation_id
        )
        .order_by("id")
        .values_list("user_id", "subject", "enabled", "deleted_at")
    )


def subjects_of_users(
    *, organisation_id: UUID, user_ids: Collection[UUID]
) -> tuple[tuple[UUID, str, bool], ...]:
    """`realm_subjects` for these people only, tombstoned subjects left out."""
    return tuple(
        (user_id, subject, enabled and deleted_at is None)
        for user_id, subject, enabled, deleted_at in Identity.objects.filter(
            organisation_id=organisation_id, user_id__in=user_ids
        )
        .exclude(subject__startswith="erased:")
        .order_by("id")
        .values_list("user_id", "subject", "enabled", "deleted_at")
    )


def users_by_lowered_subject(
    *, organisation_id: UUID, lowered_subjects: Collection[str]
) -> dict[str, set[UUID]]:
    """Everyone in the organisation's realm whose subject lowercases to one of these, disabled and
    soft-deleted rows included. Two people under one key cannot be told apart by it."""
    owners: dict[str, set[UUID]] = {}
    for lowered, user_id in (
        Identity.objects.filter(organisation_id=organisation_id)
        .annotate(lowered_subject=Lower("subject"))
        .filter(lowered_subject__in=lowered_subjects)
        .values_list("lowered_subject", "user_id")
    ):
        owners.setdefault(lowered, set()).add(user_id)
    return owners


def realm_subjects_by_organisation(
    *, organisation_ids: tuple[UUID, ...]
) -> tuple[tuple[UUID, UUID, str, bool], ...]:
    """Every non-tombstoned identity row across `organisation_ids` as
    `(organisation_id, user_id, subject, usable)` for shared-host member-set union."""
    if not organisation_ids:
        return ()
    return tuple(
        (org_id, user_id, subject, enabled and deleted_at is None)
        for org_id, user_id, subject, enabled, deleted_at in Identity.objects.filter(
            organisation_id__in=organisation_ids
        )
        .exclude(subject__startswith="erased:")
        .order_by("id")
        .values_list("organisation_id", "user_id", "subject", "enabled", "deleted_at")
    )


def all_identity_organisation_ids(*, issuer: str, subject: str) -> tuple[UUID, ...]:
    """All organisation IDs ever bound to `(issuer, subject)`, including disabled/deleted rows."""
    if not is_storable_subject(subject):
        return ()
    return tuple(
        Identity.objects.filter(
            issuer=issuer,
            subject=subject,
            organisation_id__isnull=False,
        )
        .order_by("id")
        .values_list("organisation_id", flat=True)
    )


@dataclass(frozen=True, slots=True, repr=False)
class ActiveOrganisationIdentity:
    id: UUID
    user_id: UUID
    organisation_id: UUID
    issuer: str
    realm: str


def identity_user_ids(*, identity_ids: set[UUID]) -> set[UUID]:
    """Every person id referenced by `identity_ids`, including disabled or soft-deleted rows."""
    return set(Identity.objects.filter(id__in=identity_ids).values_list("user_id", flat=True))


def active_organisation_identities(
    *, identity_ids: set[UUID]
) -> tuple[ActiveOrganisationIdentity, ...]:
    """Enabled customer identities with enabled persons for `identity_ids`."""
    return tuple(
        ActiveOrganisationIdentity(*row)
        for row in Identity.objects.filter(
            id__in=identity_ids,
            enabled=True,
            deleted_at__isnull=True,
            user__enabled=True,
            user__deleted_at__isnull=True,
            organisation__isnull=False,
        ).values_list("id", "user_id", "organisation_id", "issuer", "realm")
    )


def person_contacts(*, user_ids: tuple[UUID, ...]) -> tuple[PersonSnapshot, ...]:
    """Bounded descriptive contacts, including disabled retained people; never authority."""
    if len(user_ids) > 200:
        raise ValueError("contact snapshot exceeds directory page bound")
    return tuple(
        PersonSnapshot(*row)
        for row in User.objects.filter(id__in=user_ids, deleted_at__isnull=True)
        .order_by("id")
        .values_list("id", "email", "display_name")
    )


# ---------------------------------------------------------------------------- staff reads ----


@dataclass(frozen=True, slots=True, repr=False)
class StaffIdentitySnapshot:
    id: UUID
    user_id: UUID
    issuer: str
    subject: str


def current_staff_identity(*, issuer: str, subject: str) -> StaffIdentitySnapshot | None:
    """The enabled staff identity of (issuer, subject), with its enabled person; else None."""
    found = (
        Identity.objects.filter(
            issuer=issuer,
            subject=subject,
            organisation__isnull=True,
            realm=STAFF_REALM,
            enabled=True,
            deleted_at__isnull=True,
            user__enabled=True,
            user__deleted_at__isnull=True,
        )
        .values_list("id", "user_id", "issuer", "subject")
        .first()
    )
    return None if found is None else StaffIdentitySnapshot(*found)


def current_staff_grant(
    *,
    identity_id: UUID,
    role: str,
    any_identity: bool = False,
    any_role: bool = False,
    revoked_counts: bool = False,
    disabled_identity_counts: bool = False,
    deleted_identity_counts: bool = False,
    disabled_person_counts: bool = False,
    deleted_person_counts: bool = False,
    database: BaseDatabaseWrapper | None = None,
    lock_principal: bool = False,
) -> UUID | None:
    """The id of the identity's grant of `role` that is not revoked, of an enabled, not deleted
    staff identity of an enabled, not deleted person, read now and locked `FOR SHARE` until the
    caller's transaction ends; or None. A revocation of that grant waits for the caller, and one
    that committed first, or that holds the row when this read arrives, is seen.

    The keywords are the job queue's mutant switches (docs/specs/JOB_QUEUE.md §9.2), each dropping
    one clause of the read: the queue passes its own flags, and every other caller leaves them
    False.

    The pilot operator's explicit authorization connection may hold the identity and person too,
    while the queue keeps its default connection and transaction rules. Existing callers use the
    default connection and grant-only lock unchanged.
    """
    clauses = ["i.organisation_id IS NULL"]
    parameters: list[UUID | str] = []
    if not any_identity:
        clauses.append("r.identity_id = %s")
        parameters.append(identity_id)
    if not any_role:
        clauses.append("r.role = %s")
        parameters.append(role)
    if not revoked_counts:
        clauses.append("r.revoked_at IS NULL")
    if not disabled_identity_counts:
        clauses.append("i.enabled")
    if not deleted_identity_counts:
        clauses.append("i.deleted_at IS NULL")
    if not disabled_person_counts:
        clauses.append("u.enabled")
    if not deleted_person_counts:
        clauses.append("u.deleted_at IS NULL")
    where = " AND ".join(clauses)  # fixed clauses only; every value is a bound parameter
    locked = "r, i, u" if lock_principal else "r"
    statement = (
        "SELECT r.id FROM identity_staffrole r "  # noqa: S608
        "JOIN identity_identity i ON i.id = r.identity_id "
        f"JOIN identity_user u ON u.id = i.user_id WHERE {where} "
        f"ORDER BY r.id LIMIT 1 FOR SHARE OF {locked}"
    )
    selected = connection if database is None else database
    with selected.cursor() as cursor:
        cursor.execute(statement, parameters)
        found = cursor.fetchone()
    return None if found is None else UUID(str(found[0]))


@dataclass(frozen=True, slots=True, repr=False)
class DeliveryIdentity:
    id: UUID
    user_id: UUID
    organisation_id: UUID | None
    email: str
    issuer: str
    subject: str


def delivery_identity(*, identity_id: UUID) -> DeliveryIdentity | None:
    """An enabled identity; the calling delivery policy binds its person and organisation."""
    row = Identity.objects.filter(id=identity_id, enabled=True, deleted_at__isnull=True).first()
    if row is None:
        return None
    return DeliveryIdentity(
        row.id, row.user_id, row.organisation_id, row.email, row.issuer, row.subject
    )


def delivery_identity_exists(*, user_id: UUID, organisation_id: UUID) -> bool:
    return Identity.objects.filter(
        user_id=user_id, organisation_id=organisation_id, enabled=True, deleted_at__isnull=True
    ).exists()


def lock_user(*, user_id: UUID) -> bool:
    """Hold a shared person fence if the row still exists."""
    return lock_user_fence_if_present(user_id=user_id)


def lock_user_fence_if_present(*, user_id: UUID) -> bool:
    """Hold a shared person fence after membership/identity and before organisation/workspace."""
    with connection.cursor() as cursor:
        cursor.execute(
            "SELECT id FROM identity_user WHERE id = %s FOR SHARE",
            [user_id],
        )
        return cursor.fetchone() is not None


def lock_user_fence(*, user_id: UUID) -> None:
    """Hold a shared person fence after membership/identity and before organisation/workspace."""
    if not lock_user_fence_if_present(user_id=user_id):
        raise User.DoesNotExist("User matching query does not exist.")


def lock_delivery_identity(*, identity_id: UUID) -> None:
    """Hold a shared identity fence in the caller's transaction."""
    if not lock_delivery_identity_if_present(identity_id=identity_id):
        raise Identity.DoesNotExist("Identity matching query does not exist.")


def lock_delivery_identity_if_present(*, identity_id: UUID) -> bool:
    """Hold a shared identity fence if the row still exists."""
    with connection.cursor() as cursor:
        cursor.execute(
            "SELECT id FROM identity_identity WHERE id = %s FOR SHARE",
            [identity_id],
        )
        return cursor.fetchone() is not None


def lock_delivery_identities(*, user_id: UUID, organisation_id: UUID) -> None:
    """Hold shared fences on all current identities in deterministic primary-key order."""
    with connection.cursor() as cursor:
        cursor.execute(
            "SELECT id FROM identity_identity"
            " WHERE user_id = %s AND organisation_id = %s"
            " ORDER BY id FOR SHARE",
            [user_id, organisation_id],
        )
        cursor.fetchall()


def first_organisation_identity_id(*, organisation_id: UUID, user_id: UUID) -> UUID | None:
    """First undeleted identity, including disabled rows, for the delivery lock order."""
    return (
        Identity.objects.filter(
            organisation_id=organisation_id, user_id=user_id, deleted_at__isnull=True
        )
        .order_by("id")
        .values_list("id", flat=True)
        .first()
    )


def enabled_user(*, user_id: UUID) -> bool:
    return User.objects.filter(id=user_id, enabled=True, deleted_at__isnull=True).exists()


def enabled_email_user_ids(*, organisation_id: UUID, email: str) -> set[UUID]:
    """All enabled identity owners matching an exported email; ambiguity stays explicit."""
    return set(
        Identity.objects.filter(
            organisation_id=organisation_id,
            enabled=True,
            deleted_at__isnull=True,
            email__iexact=email,
        ).values_list("user_id", flat=True)
    )


def lock_guest_identity(*, identity_id: UUID) -> None:
    """Serialize guest grant creation without exporting a stored model."""
    Identity.objects.select_for_update().get(id=identity_id)


def first_enabled_staff_operator_identity_id() -> UUID | None:
    """First active `staff_operator` identity backed by an enabled person, or None."""
    with connection.cursor() as cursor:
        cursor.execute(
            "SELECT r.identity_id FROM identity_staffrole r "
            "JOIN identity_identity i ON i.id = r.identity_id "
            "JOIN identity_user u ON u.id = i.user_id "
            "WHERE i.organisation_id IS NULL "
            "  AND r.role = 'staff_operator' "
            "  AND r.revoked_at IS NULL "
            "  AND i.enabled AND i.deleted_at IS NULL "
            "  AND u.enabled AND u.deleted_at IS NULL "
            "ORDER BY r.id LIMIT 1"
        )
        found = cursor.fetchone()
    return None if found is None else UUID(str(found[0]))


def user_exists(*, user_id: UUID) -> bool:
    return User.objects.filter(id=user_id).exists()


def is_user_pii_purged(*, user_id: UUID) -> bool:
    """Return True when the person is absent or disabled with erased email and display_name."""
    row = User.objects.filter(id=user_id).values_list("enabled", "email", "display_name").first()
    if row is None:
        return True
    enabled, email, display_name = row
    return (not enabled) and email == f"erased:{user_id}" and display_name is None


def count_unerased_identities_for_organisation(*, organisation_id: UUID) -> int:
    """Count remaining enabled or un-scrubbed identity rows for an erased organisation."""
    with connection.cursor() as cursor:
        cursor.execute(
            "SELECT count(*) FROM identity_identity "
            "WHERE organisation_id = %s AND (enabled OR email <> 'erased:' || id::text)",
            [organisation_id],
        )
        row = cursor.fetchone()
    return int(row[0]) if row is not None else 0


def count_unerased_identities_for_user(*, user_id: UUID) -> int:
    """Count remaining enabled or un-scrubbed identity rows for an erased person."""
    with connection.cursor() as cursor:
        cursor.execute(
            "SELECT count(*) FROM identity_identity "
            "WHERE user_id = %s AND (enabled OR email <> 'erased:' || id::text)",
            [user_id],
        )
        row = cursor.fetchone()
    return int(row[0]) if row is not None else 0


def count_unscrubbed_identity_subjects_for_organisation(*, organisation_id: UUID) -> int:
    """Count identity rows in an erased organisation whose retained `subject` is un-pseudonymized."""
    with connection.cursor() as cursor:
        cursor.execute(
            "SELECT count(*) FROM identity_identity "
            "WHERE organisation_id = %s AND subject <> 'erased:' || id::text",
            [organisation_id],
        )
        row = cursor.fetchone()
    return int(row[0]) if row is not None else 0


def count_unscrubbed_identity_subjects_for_user(*, user_id: UUID) -> int:
    """Count identity rows of an erased person whose retained `subject` is un-pseudonymized."""
    with connection.cursor() as cursor:
        cursor.execute(
            "SELECT count(*) FROM identity_identity "
            "WHERE user_id = %s AND subject <> 'erased:' || id::text",
            [user_id],
        )
        row = cursor.fetchone()
    return int(row[0]) if row is not None else 0


def person_email_sha256s(*, user_id: UUID) -> tuple[str, ...]:
    """Return sorted SHA-256 hex digests of non-erased emails currently held on `user_id`."""
    with connection.cursor() as cursor:
        cursor.execute(
            "SELECT DISTINCT encode(sha256(convert_to(em, 'UTF8')), 'hex') FROM ("
            "  SELECT lower(btrim(email)) AS em FROM identity_user WHERE id = %s "
            "  UNION "
            "  SELECT lower(btrim(email)) AS em FROM identity_identity WHERE user_id = %s"
            ") raw WHERE em IS NOT NULL AND em <> '' AND em NOT LIKE 'erased:%%' "
            "ORDER BY 1",
            [user_id, user_id],
        )
        return tuple(str(row[0]) for row in cursor.fetchall())


def person_principal_sha256s(*, user_id: UUID) -> tuple[str, ...]:
    """Return sorted SHA-256 hex digests of `(issuer || NUL || subject)` for `user_id`."""
    with connection.cursor() as cursor:
        cursor.execute(
            "SELECT DISTINCT encode("
            "  sha256(convert_to(issuer, 'UTF8') || decode('00', 'hex') || convert_to(subject, 'UTF8')), "
            "  'hex'"
            ") FROM identity_identity "
            "WHERE user_id = %s AND subject NOT LIKE 'erased:%%' "
            "ORDER BY 1",
            [user_id],
        )
        return tuple(str(row[0]) for row in cursor.fetchall())


def count_residual_passport_for_organisation(
    *,
    organisation_id: UUID,
    unshared_user_ids: tuple[str, ...] = (),
    unshared_email_sha256s: tuple[str, ...] = (),
) -> int:
    """Count remaining Kodera Passport operational rows belonging to an erased organisation."""
    with connection.cursor() as cursor:
        cursor.execute("SELECT to_regclass('public.identity_passportworkspacecontext') IS NOT NULL")
        if not cursor.fetchone()[0]:
            return 0
        cursor.execute(
            "SELECT ("
            "  SELECT count(*) FROM identity_passportworkspacecontext "
            "  WHERE active_organisation_id = %s"
            ") + ("
            "  SELECT count(*) FROM identity_passportoutboxbinding "
            "  WHERE organisation_id = %s"
            ") + ("
            "  SELECT count(*) FROM identity_passportmagiclinktoken t "
            "  WHERE t.delivery_id IN ("
            "    SELECT b.delivery_id FROM identity_passportoutboxbinding b WHERE b.organisation_id = %s"
            "  ) OR (t.user_id IS NOT NULL AND t.user_id::text = ANY(%s)) "
            "    OR (t.user_id IS NULL AND encode("
            "      sha256(convert_to(lower(btrim(t.email_normalized)), 'UTF8')), 'hex'"
            "    ) = ANY(%s))"
            ")",
            [
                organisation_id,
                organisation_id,
                organisation_id,
                list(unshared_user_ids),
                list(unshared_email_sha256s),
            ],
        )
        row = cursor.fetchone()
    return int(row[0]) if row is not None else 0


def count_residual_passport_for_user(
    *,
    user_id: UUID,
    email_sha256s: tuple[str, ...] = (),
) -> int:
    """Count remaining Kodera Passport workspace contexts, magic-link tokens, or bindings for `user_id`."""
    with connection.cursor() as cursor:
        cursor.execute("SELECT to_regclass('public.identity_passportworkspacecontext') IS NOT NULL")
        if not cursor.fetchone()[0]:
            return 0
        cursor.execute(
            "SELECT ("
            "  SELECT count(*) FROM identity_passportworkspacecontext WHERE user_id = %s"
            ") + ("
            "  SELECT count(*) FROM identity_passportoutboxbinding WHERE user_id = %s"
            ") + ("
            "  SELECT count(*) FROM identity_passportmagiclinktoken t "
            "  WHERE t.user_id = %s "
            "     OR encode(sha256(convert_to(lower(btrim(t.email_normalized)), 'UTF8')), 'hex') = ANY(%s)"
            ")",
            [user_id, user_id, user_id, list(email_sha256s)],
        )
        row = cursor.fetchone()
    return int(row[0]) if row is not None else 0


def organisation_identity_exists(*, organisation_id: UUID, issuer: str, subject: str) -> bool:
    """Return True if any identity row (even disabled or soft-deleted) exists in `organisation_id`."""
    return Identity.objects.filter(
        organisation_id=organisation_id, issuer=issuer, subject=subject
    ).exists()


def active_shared_issuer_identity_for_user(
    *, user_id: UUID, issuer: str
) -> tuple[PersonSnapshot, IdentitySnapshot] | None:
    """Return an enabled customer identity of `user_id` on `issuer`, preferring default community."""
    ident = (
        Identity.objects.select_related("user")
        .filter(
            user_id=user_id,
            issuer=issuer,
            organisation__isnull=False,
            enabled=True,
            deleted_at__isnull=True,
            user__enabled=True,
            user__deleted_at__isnull=True,
        )
        .order_by("-organisation__is_default_community", "id")
        .first()
    )
    if ident is None:
        return None
    user = ident.user
    return PersonSnapshot(user.id, user.email, user.display_name), _snapshot(ident)


def user_identity_organisation_ids(*, user_id: UUID) -> tuple[UUID, ...]:
    """Return all distinct non-null `organisation_id` values ever bound to `user_id`."""
    return tuple(
        Identity.objects.filter(user_id=user_id, organisation_id__isnull=False)
        .order_by("organisation_id")
        .values_list("organisation_id", flat=True)
        .distinct()
    )


def organisation_user_identity_id(*, user_id: UUID, organisation_id: UUID) -> UUID | None:
    """Return the identity UUID of `user_id` inside `organisation_id`, or `None`."""
    return (
        Identity.objects.filter(user_id=user_id, organisation_id=organisation_id)
        .values_list("id", flat=True)
        .first()
    )


def is_identity_and_user_enabled(*, identity_id: UUID, user_id: UUID) -> bool:
    """Return True when both `identity_id` and `user_id` remain enabled."""
    return (
        Identity.objects.filter(id=identity_id, enabled=True).exists()
        and User.objects.filter(id=user_id, enabled=True).exists()
    )
