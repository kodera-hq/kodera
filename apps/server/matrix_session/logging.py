"""One allowlisted completion record per response, independent of HTTP access logging."""

import hashlib
import json
import logging
import re
from typing import TYPE_CHECKING
from urllib.parse import urlsplit

if TYPE_CHECKING:
    from .id_token import VerifiedIdToken

log = logging.getLogger("matrix_session.server")


def completion(
    event: str,
    request_id: str,
    outcome: str,
    status: int,
    claims: "VerifiedIdToken | None",
    devices: tuple[str, ...],
    server_name: str,
    failure_type: str | None = None,
) -> None:
    record: dict[str, object] = dict(
        event=event, request_id=request_id, outcome=outcome, status=status
    )
    if failure_type is not None:
        record["failure_type"] = failure_type
    if claims is not None:
        record.update(
            issuer_host=urlsplit(claims.issuer).hostname,
            jti_hash=hashlib.sha256(claims.jti.encode("utf-8", "surrogatepass")).hexdigest()[:12],
            device_ids=devices,
        )
        if status >= 400 and re.fullmatch(
            r"[a-fA-F0-9]{8}(?:-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}", claims.subject
        ):
            record["user_id"] = f"@{claims.subject.lower()}:{server_name}"
    log.log(logging.WARNING if status >= 400 else logging.INFO, json.dumps(record))
