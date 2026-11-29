"""Queue-only owner admission and principal-bound reads surviving workspace cutoff."""

import hashlib
import hmac
import json
from datetime import datetime, timedelta
from uuid import UUID

from django.db import DatabaseError, connection, transaction
from django.db.models import Q
from django.http import HttpRequest
from django.utils.crypto import salted_hmac

from apps.identity.lifecycle_queries import (
    active_workspace_identities,
    deletion_requester_is_revoked,
)
from apps.orgs.lifecycle_models import WorkspaceDeletionRequest
from apps.orgs.models import Membership, Organisation
from apps.orgs.privacy_models import AccountErasure, PrivacyErasure
from core.db.ids import new_uuid7
from services.identity.access_tokens import VerifiedAccessToken


def principal_digest(issuer: str, subject: str) -> str:
    return hashlib.sha256((issuer + "\x00" + subject).encode()).hexdigest()


def request_digest(request: HttpRequest) -> str:
    body = json.loads(request.body)
    canonical = {"confirmation": "delete", "reason": body.get("reason", "")}
    return hashlib.sha256(
        json.dumps(canonical, sort_keys=True, separators=(",", ":")).encode()
    ).hexdigest()


def admission_authorization(
    *,
    request_id: UUID,
    organisation_id: UUID,
    user_id: UUID,
    principal: str,
    audience: str,
    digest: str,
    key: str,
) -> str:
    """Bind the authenticated HTTP decision independently of database credentials.

    The API and operator share the application signing secret, which is absent from
    database grants. Copying owner UUIDs or hashes cannot forge this authorization.
    """
    payload = json.dumps(
        [str(request_id), str(organisation_id), str(user_id), principal, audience, digest, key],
        separators=(",", ":"),
    )
    return salted_hmac("workspace-deletion-admission-v1", payload, algorithm="sha256").hexdigest()


def authorized_admission(row: WorkspaceDeletionRequest) -> bool:
    expected = admission_authorization(
        request_id=row.id,
        organisation_id=row.organisation_reference,
        user_id=row.requester_user_id,
        principal=row.requester_principal_sha256,
        audience=row.requester_audience,
        digest=row.request_sha256,
        key=row.idempotency_key,
    )
    return hmac.compare_digest(expected.encode(), row.authorization_sha256.encode())


def check_replay(request: HttpRequest, row: WorkspaceDeletionRequest) -> None:
    from .privacy_selectors import PrivacyHttpError

    if row.request_sha256 != request_digest(request):
        raise PrivacyHttpError("conflict")


@transaction.atomic
def read_admission(
    organisation_id: UUID,
    verified: VerifiedAccessToken,
    *,
    request_id: UUID | None = None,
    key: str | None = None,
) -> WorkspaceDeletionRequest | None:
    from apps.identity.selectors import current_identity, current_identity_for_organisation

    from .privacy_selectors import PrivacyHttpError

    def ensure_known_identity() -> None:
        if (
            current_identity_for_organisation(
                organisation_id=organisation_id, issuer=verified.issuer, subject=verified.subject
            )
            or current_identity(issuer=verified.issuer, subject=verified.subject)
        ) is None:
            raise PrivacyHttpError("identity-unknown")

    org = Organisation.objects.filter(pk=organisation_id).first()
    if org is None or org.state != "closed":
        ensure_known_identity()
    rows = WorkspaceDeletionRequest.objects.filter(organisation_reference=organisation_id)
    row = (
        rows.filter(Q(id=request_id) | Q(erasure_id=request_id)).first()
        if request_id
        else rows.filter(idempotency_key=key).first()
    )
    if row is None or org is None:
        return None
    if row.requester_principal_sha256 != principal_digest(verified.issuer, verified.subject):
        ensure_known_identity()
        raise PrivacyHttpError("forbidden")
    if (
        org.issuer != verified.issuer
        or row.requester_audience != org.oidc_audience
        or (org.oidc_audience and org.oidc_audience not in verified.audience)
    ):
        raise PrivacyHttpError("forbidden")
    # Core purge pseudonymises an otherwise valid requester; an explicit person
    # revocation before that purge must still invalidate the surviving projection.
    if AccountErasure.objects.filter(
        user_reference=row.requester_user_id
    ).exists() or deletion_requester_is_revoked(
        user_id=row.requester_user_id,
        organisation_id=organisation_id,
        issuer=verified.issuer,
        subject=verified.subject,
    ):
        raise PrivacyHttpError("identity-unknown")
    if not authorized_admission(row):
        raise PrivacyHttpError("conflict")
    if org.state != "closed":
        from apps.orgs.actor_selectors import (
            TenantCallerNotFoundError,
            TenantCallerUnknownError,
            read_tenant_caller,
        )

        try:
            caller = read_tenant_caller(verified=verified, organisation_id=organisation_id)
        except TenantCallerUnknownError:
            raise PrivacyHttpError("identity-unknown") from None
        except TenantCallerNotFoundError:
            raise PrivacyHttpError("forbidden") from None
        if caller.role != "org_owner":
            raise PrivacyHttpError("forbidden")
    return row


def project(admission: WorkspaceDeletionRequest) -> tuple[bytes, str]:
    from .privacy_selectors import _lifecycle

    if admission.erasure_id:
        value = _lifecycle(
            PrivacyErasure.objects.get(pk=admission.erasure_id), "workspace", "deletion"
        )
        value["id"] = str(admission.id)
        value["requestedAt"] = admission.created_at.isoformat()
    else:
        value = {
            "id": str(admission.id),
            "scope": "workspace",
            "kind": "deletion",
            "status": "failed" if admission.status == "conflict" else "queued",
            "requestedAt": admission.created_at.isoformat(),
            "updatedAt": admission.updated_at.isoformat(),
            "expiresAt": None,
            "purgeAfter": None,
            "failureCode": None,
        }
    content = json.dumps(value, sort_keys=True).encode()
    return content, '"' + hashlib.sha256(content).hexdigest() + '"'


def admit(
    request: HttpRequest, verified: VerifiedAccessToken, organisation_id: UUID, user_id: UUID
) -> tuple[WorkspaceDeletionRequest, bool]:
    from .privacy_selectors import PrivacyHttpError

    key = request.headers["Idempotency-Key"]
    try:
        with transaction.atomic(), connection.cursor() as cursor:
            cursor.execute("SET LOCAL lock_timeout='3s'")
            cursor.execute(
                "SELECT pg_advisory_xact_lock(hashtextextended('privacy_erasure_cutoff:' || %s,0))",
                [str(organisation_id)],
            )
            existing = read_admission(organisation_id, verified, key=key)
            if existing:
                check_replay(request, existing)
                return existing, True
            org = Organisation.objects.get(pk=organisation_id)
            request_id = new_uuid7()
            principal = principal_digest(verified.issuer, verified.subject)
            digest = request_digest(request)
            authorization = admission_authorization(
                request_id=request_id,
                organisation_id=organisation_id,
                user_id=user_id,
                principal=principal,
                audience=org.oidc_audience,
                digest=digest,
                key=key,
            )
            # Omit operator-owned status and erasure_id from the INSERT entirely.
            cursor.execute(
                "INSERT INTO orgs_workspacedeletionrequest "
                "(id,created_at,updated_at,organisation_reference,requester_user_id,requester_principal_sha256,requester_audience,request_sha256,authorization_sha256,idempotency_key,reason) "
                "VALUES (%s,clock_timestamp(),clock_timestamp(),%s,%s,%s,%s,%s,%s,%s,%s)",
                [
                    request_id,
                    organisation_id,
                    user_id,
                    principal,
                    org.oidc_audience,
                    digest,
                    authorization,
                    key,
                    json.loads(request.body).get("reason", ""),
                ],
            )
            return WorkspaceDeletionRequest.objects.get(pk=request_id), False
    except DatabaseError as error:
        constraint = getattr(getattr(error.__cause__, "diag", None), "constraint_name", "")
        code = getattr(error.__cause__, "sqlstate", "")
        if constraint == "workspace_deletion_delivery_drain" or code in {"55P03", "57014"}:
            raise PrivacyHttpError("service-unavailable") from None
        if code == "23514":
            raise PrivacyHttpError("conflict") from None
        raise


def advance_workspace_deletion(request_id: UUID, *, now: datetime | None = None) -> bool:
    """Operator-only consumer; reauthorize under the same fence as cutoff."""
    with transaction.atomic():
        initial = WorkspaceDeletionRequest.objects.get(pk=request_id)
        with connection.cursor() as cursor:
            cursor.execute("SET LOCAL lock_timeout='3s'")
            cursor.execute(
                "SELECT pg_advisory_xact_lock(hashtextextended('privacy_erasure_cutoff:' || %s,0))",
                [str(initial.organisation_reference)],
            )
        row = WorkspaceDeletionRequest.objects.select_for_update().get(pk=request_id)
        if row.status != "queued":
            return False
        from .erasure_services import database_now

        if row.created_at + timedelta(days=1) > (now or database_now()):
            return False
        org = Organisation.objects.select_for_update().get(pk=row.organisation_reference)
        owner = Membership.objects.filter(
            organisation=org,
            user_id=row.requester_user_id,
            role="org_owner",
            state="active",
            accepted_at__isnull=False,
            deleted_at__isnull=True,
            user__enabled=True,
            user__deleted_at__isnull=True,
        ).exists()
        identities = active_workspace_identities(
            user_id=row.requester_user_id, organisation_id=org.id, issuer=org.issuer
        )
        identity = next(
            (
                i
                for i in identities
                if principal_digest(i.issuer, i.subject) == row.requester_principal_sha256
            ),
            None,
        )
        if (
            not authorized_admission(row)
            or not owner
            or identity is None
            or org.state != "active"
            or org.deleted_at
            or org.is_default_community
            or org.slug == "community"
            or org.oidc_audience != row.requester_audience
        ):
            row.status, row.reason = "conflict", ""
            row.save(update_fields=["status", "reason", "updated_at"])
            return False
        with connection.cursor() as cursor:
            cursor.execute("SELECT workspace_commercial_hold(%s,false)", [org.id])
            if cursor.fetchone()[0]:
                row.status, row.reason = "conflict", ""
                row.save(update_fields=["status", "reason", "updated_at"])
                return False
            cursor.execute(
                "SELECT privacy_workspace_cutoff(%s,%s,'OWNER-1',%s,clock_timestamp(),%s)",
                [row.id, org.id, row.request_sha256, identity.id],
            )
        row.erasure_id, row.status, row.reason = row.id, "running", ""
        row.save(update_fields=["erasure_id", "status", "reason", "updated_at"])
        return True
