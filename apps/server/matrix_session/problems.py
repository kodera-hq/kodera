"""Public problem types and retry intervals of the Matrix session contract."""

from http import HTTPStatus

TYPES = {
    400: "malformed-request",
    401: "unauthenticated",
    403: "access-ended",
    404: "malformed-request",
    405: "malformed-request",
    408: "malformed-request",
    409: "account-not-ready",
    413: "payload-too-large",
    415: "unsupported-media-type",
    429: "rate-limited",
    431: "header-too-large",
    503: "exchange-unavailable",
}


class ProblemError(Exception):
    def __init__(self, status: int, *, retry_after: int | None = None) -> None:
        self.status = status
        self.outcome = TYPES[status]
        if status == 429 and retry_after is None:
            raise ValueError("a rate limit requires its wait time")
        self.retry_after = 15 if status == 503 else retry_after
        if status == 409 and retry_after is None:
            self.retry_after = 30
        if self.retry_after is not None and self.retry_after < 1:
            raise ValueError("retry interval must be positive")
        super().__init__(self.outcome)

    def document(self, request_id: str) -> dict[str, object]:
        body: dict[str, object] = {
            "type": "https://kodera.io/problems/" + self.outcome,
            "title": HTTPStatus(self.status).phrase,
            "status": self.status,
            "request_id": request_id,
        }
        if self.retry_after is not None:
            body["retry_after_s"] = self.retry_after
        return body
