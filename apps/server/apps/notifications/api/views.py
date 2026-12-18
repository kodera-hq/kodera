"""Authenticated inbox and per-device empty-wakeup subscriptions."""

import logging
from uuid import UUID

from django.core.exceptions import RequestDataTooBig
from django.db import DatabaseError
from django.http import HttpRequest, HttpResponse

from core.api.scopes import Operation, declares
from services.identity.access_tokens import VerifiedAccessToken

from .. import gateway, services as service
from ..services import RefusalError
from . import http, responses

log = logging.getLogger(__name__)


@declares(Operation("GET", "listNotifications", "notification:read"))
def inbox(request: HttpRequest) -> HttpResponse:
    def get(verified: VerifiedAccessToken, request_id: str) -> HttpResponse:
        if set(request.GET) - {"cursor", "limit"} or any(
            len(v) != 1 for _, v in request.GET.lists()
        ):
            raise RefusalError(400)
        try:
            limit = int(request.GET.get("limit", "50"))
        except ValueError:
            raise RefusalError(400) from None
        return http.json_response(
            service.inbox(verified=verified, cursor=request.GET.get("cursor"), limit=limit)
        )

    return http.serve(request, {"GET": get})


@declares(Operation("POST", "markNotificationsRead", "notification:create"))
def read(request: HttpRequest) -> HttpResponse:
    def post(verified: VerifiedAccessToken, request_id: str) -> HttpResponse:
        data = http.body(request, {"ids"}, {"ids"})
        if not isinstance(data["ids"], list) or not 1 <= len(data["ids"]) <= 200:
            raise RefusalError(422)
        service.mark_read(
            verified=verified, ids=[http.uuid(i) for i in data["ids"]], request_id=request_id
        )
        return HttpResponse(status=204)

    return http.serve(request, {"POST": post})


@declares(Operation("GET", "getPushPublicKey", "push_subscription:read"))
def public_key(request: HttpRequest) -> HttpResponse:
    return http.serve(
        request,
        {
            "GET": lambda verified, request_id: http.json_response(
                {"publicKey": service.public_key(), "payloadMode": "empty"}, etag=True
            )
        },
    )


@declares(
    Operation("PUT", "putPushSubscription", "push_subscription:update"),
    Operation("DELETE", "deletePushSubscription", "push_subscription:delete"),
)
def subscription(request: HttpRequest, device_id: UUID) -> HttpResponse:
    def put(verified: VerifiedAccessToken, request_id: str) -> HttpResponse:
        data = http.body(
            request,
            {
                "endpoint",
                "p256dh",
                "auth",
                "platform",
                "transport",
                "token",
                "appId",
                "apnsEnvironment",
            },
            set(),
        )
        service.put_subscription(
            verified=verified, device_id=device_id, body=data, request_id=request_id
        )
        return HttpResponse(status=204)

    def delete(verified: VerifiedAccessToken, request_id: str) -> HttpResponse:
        service.delete_subscription(verified=verified, device_id=device_id, request_id=request_id)
        return HttpResponse(status=204)

    return http.serve(request, {"PUT": put, "DELETE": delete})


def _read_bounded_body(request: HttpRequest, *, limit: int) -> bytes:
    """Read at most `limit + 1` bytes from the request stream before Django buffers large bodies."""
    content_length = request.META.get("CONTENT_LENGTH", "")
    if isinstance(content_length, str) and content_length.isdigit():
        if int(content_length) > limit:
            raise RefusalError(413, "payload-too-large")
    environ = getattr(request, "environ", None)
    if isinstance(environ, dict) and environ.get("wsgi.input_terminated"):
        raw_body = bytes(environ["wsgi.input"].read(limit + 1))
    else:
        raw_body = request.read(limit + 1)
    if len(raw_body) > limit:
        raise RefusalError(413, "payload-too-large")
    return raw_body


# Note: This route is authenticated via constant-time gateway bearer secret (NOT customer OIDC).
# It declares `receiveMatrixPushNotify` for the closed view-scope & served-operations inventory.
@declares(Operation("POST", "receiveMatrixPushNotify", "push_subscription:update"))
def matrix_push_notify(request: HttpRequest) -> HttpResponse:
    request_id = responses.request_id(request)
    try:
        if request.method != "POST":
            response = http.problem(RefusalError(405), request_id)
            response["Allow"] = "POST"
            return responses.finish(response, request_id)
        gateway.verify_gateway_bearer(request.headers.get("Authorization", ""))
        if request.content_type != "application/json":
            raise RefusalError(400, "malformed-request")
        raw_body = _read_bounded_body(request, limit=gateway.MAX_GATEWAY_BODY_BYTES)
        result = gateway.notify_gateway(raw_body)
        response = http.json_response(result, status=200)
    except RequestDataTooBig:
        response = http.problem(RefusalError(413, "payload-too-large"), request_id)
    except RefusalError as failure:
        response = http.problem(failure, request_id)
    except DatabaseError as exc:
        log.error(
            "matrix_push_gateway_db_error request_id=%s exception=%s",
            request_id,
            type(exc).__name__,
        )
        response = http.problem(RefusalError(503, "service-unavailable"), request_id)
    return responses.finish(response, request_id)


@declares(
    Operation("PUT", "putNotificationPresence", "presence_lease:update"),
    Operation("DELETE", "deleteNotificationPresence", "presence_lease:delete"),
)
def presence(request: HttpRequest, device_id: UUID) -> HttpResponse:
    def put(verified: VerifiedAccessToken, request_id: str) -> HttpResponse:
        data = http.body(request, {"platform", "ttlSeconds"}, {"platform"})
        lease = service.put_presence(
            verified=verified, device_id=device_id, body=data, request_id=request_id
        )
        return http.json_response(lease)

    def delete(verified: VerifiedAccessToken, request_id: str) -> HttpResponse:
        service.delete_presence(verified=verified, device_id=device_id, request_id=request_id)
        return HttpResponse(status=204)

    return http.serve(request, {"PUT": put, "DELETE": delete})
