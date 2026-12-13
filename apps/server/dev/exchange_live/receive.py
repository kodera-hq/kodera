"""Private Compose receiver for the disposable realm's back-channel logout."""

from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from urllib.parse import parse_qs


class Receiver(BaseHTTPRequestHandler):
    def do_POST(self) -> None:
        length = int(self.headers.get("Content-Length", "0"))
        if self.path == "/logout" and 0 < length < 16_384:
            fields = parse_qs(self.rfile.read(length).decode())
            tokens = fields.get("logout_token", [])
            if len(tokens) == 1:
                Path("/capture/logout.jwt").write_text(tokens[0], encoding="ascii")
                self.send_response(204)
                self.end_headers()
                return
        self.send_error(400)

    def log_message(self, format: str, *args: object) -> None:  # noqa: A002 - HTTP server API
        pass


if __name__ == "__main__":
    HTTPServer(("", 8080), Receiver).serve_forever()
