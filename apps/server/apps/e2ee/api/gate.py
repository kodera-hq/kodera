"""The confidential transport's off switch, answered at the edge before anything else runs.

While `KODERA_E2EE_RELAY_ENABLED` is not `true`, every route under `ROOT` answers the uniform
`503 service-unavailable`. That covers the relay operations, the signed outcome read, discovery,
verification bundles and key backups. The answer comes from `ConfidentialGateMiddleware`, which
`config/settings/base.py` installs right after `ConsoleCorsMiddleware`. So it comes before the
mutation bucket verifies a bearer or charges a principal, before the guest-scope middleware, and
before any view: nothing is authenticated, charged, read or kept. The views still refuse on their
own as well.

`ROOT` is the only prefix of these routes. `apps/e2ee/api/urls.py` and `config/customer_urls.py`
build every confidential route from it, and `tests/test_e2ee_edge_gate.py` checks that each
confidential view in the customer route graph is mounted under it.

Every settings profile loads this module with its middleware, including profiles that mount no
confidential route. So it imports nothing from the relay: no services, no views, no bearer
verification. `tests/test_e2ee_edge_gate.py` checks that its answer is byte for byte the
views' own `problem(RefusalError(503))`.
"""

import json
import re
from collections.abc import Callable

from django.conf import settings
from django.http import HttpRequest, HttpResponse

from . import responses

ROOT = "api/v1/organisations/<uuid:organisation_id>/confidential/"
_GATED = re.compile("^/" + re.escape(ROOT).replace(re.escape("<uuid:organisation_id>"), "[^/]+"))


def gated(path: str) -> bool:
    """Whether `path` (a request's `path_info`) lies under the confidential root."""
    return _GATED.match(path) is not None


def enabled() -> bool:
    return getattr(settings, "KODERA_E2EE_RELAY_ENABLED", False) is True


def unavailable(request: HttpRequest) -> HttpResponse:
    """The same `503` the relay views give while disabled: `Retry-After: 1`, never stored."""
    request_id = responses.request_id(request)
    response = HttpResponse(
        json.dumps(
            {
                "type": "https://kodera.io/problems/service-unavailable",
                "title": "Confidential transport request refused",
                "status": 503,
                "request_id": request_id,
            },
            sort_keys=True,
            separators=(",", ":"),
        ),
        status=503,
        content_type="application/problem+json",
    )
    response["Retry-After"] = "1"
    return responses.finish(response, request_id)


class ConfidentialGateMiddleware:
    """Answers every confidential route `503` while the relay is off, before any other check."""

    def __init__(self, get_response: Callable[[HttpRequest], HttpResponse]) -> None:
        self.get_response = get_response

    def __call__(self, request: HttpRequest) -> HttpResponse:
        if not enabled() and gated(request.path_info):
            return unavailable(request)
        return self.get_response(request)
