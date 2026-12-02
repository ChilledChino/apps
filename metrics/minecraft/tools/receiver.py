"""Loopback receiver matching the Aserith /api/v1/monitor/ingest plugin-key contract."""
import json
import re
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

TEST_TOKEN = "mtr_" + "0" * 48
SECOND_TEST_TOKEN = "mtr_" + "1" * 48
TOKEN_RE = re.compile(r"^Bearer mtr_[a-f0-9]{48}$")
FIELD_RE = re.compile(r"^[a-z][a-z0-9_.-]{0,63}$")
MAX_BODY = 32 * 1024


class Handler(BaseHTTPRequestHandler):
    def do_POST(self):
        if self.path != "/api/v1/monitor/ingest":
            self.send_error(404)
            return
        auth = self.headers.get("Authorization", "")
        if not TOKEN_RE.match(auth) or auth not in {f"Bearer {TEST_TOKEN}", f"Bearer {SECOND_TEST_TOKEN}"}:
            self.send_error(404)
            return
        try:
            size = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            self.send_error(400)
            return
        if size <= 0 or size > MAX_BODY:
            self.send_error(413 if size > MAX_BODY else 400)
            return
        body = self.rfile.read(size)
        if len(body) > MAX_BODY:
            self.send_error(413)
            return
        try:
            payload = json.loads(body)
            if not isinstance(payload, dict) or not set(payload).issubset({"metrics", "heartbeat"}):
                raise ValueError()
            metrics = payload.get("metrics")
            heartbeat = payload.get("heartbeat")
            if heartbeat is not None and heartbeat is not True:
                raise ValueError()
            if metrics is not None:
                if not isinstance(metrics, dict) or len(metrics) > 50:
                    raise ValueError()
                for key, val in metrics.items():
                    if not FIELD_RE.match(key) or isinstance(val, bool) or not isinstance(val, (int, float, str)):
                        raise ValueError()
            if not metrics and heartbeat is not True:
                raise ValueError()
        except ValueError:
            self.send_error(400)
            return
        self.server.received((auth[7:], payload, self.headers.get("Idempotency-Key")))
        self.send_response(204)
        self.end_headers()

    def log_message(self, *_):
        pass


if __name__ == "__main__":
    with ThreadingHTTPServer(("127.0.0.1", 8765), Handler) as server:
        server.received = lambda item: print(json.dumps(item[0]), flush=True)
        server.serve_forever()
