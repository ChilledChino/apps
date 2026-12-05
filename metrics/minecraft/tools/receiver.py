"""Loopback receiver matching the Aserith /api/v1/monitor/ingest plugin-key contract."""
import argparse
import json
import re
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

TEST_TOKEN = "mtr_" + "0" * 48
SECOND_TEST_TOKEN = "mtr_" + "1" * 48
TOKEN_RE = re.compile(r"^Bearer mtr_[a-f0-9]{48}$")
FIELD_RE = re.compile(r"^[a-z][a-z0-9_.-]{0,63}$")
MAX_BODY = 64 * 1024
VALID_TOKENS = {TEST_TOKEN, SECOND_TEST_TOKEN}


def validate_payload(payload):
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


class Handler(BaseHTTPRequestHandler):
    def do_POST(self):
        try:
            size = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            self.send_error(400)
            return
        if size <= 0 or size > MAX_BODY:
            self.send_error(413 if size > MAX_BODY else 400)
            return
        body = self.rfile.read(size)
        if len(body) != size:
            self.send_error(400)
            return
        if self.path == "/api/v1/monitor/ingest/batch":
            try:
                req = json.loads(body)
                tokens = req.get("tokens")
                payload = req.get("payload")
                idem = req.get("idempotencyKey")
                if not isinstance(tokens, list) or not (1 <= len(tokens) <= 25):
                    raise ValueError()
                validate_payload(payload)
            except ValueError:
                self.send_error(400)
                return
            results = []
            for idx, tok in enumerate(tokens):
                if isinstance(tok, str) and tok in VALID_TOKENS:
                    key_idem = str(uuid.uuid5(uuid.NAMESPACE_OID, f"{idem}-{idx}")) if idem else None
                    self.server.received((tok, payload, key_idem))
                    results.append({"index": idx, "status": 204, "ok": True})
                else:
                    results.append({"index": idx, "status": 404, "ok": False, "error": "Unknown key"})
            out = json.dumps({"results": results}).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(out)))
            self.end_headers()
            self.wfile.write(out)
            return
        if self.path != "/api/v1/monitor/ingest":
            self.send_error(404)
            return
        auth = self.headers.get("Authorization", "")
        if not TOKEN_RE.match(auth) or auth not in {f"Bearer {TEST_TOKEN}", f"Bearer {SECOND_TEST_TOKEN}"}:
            self.send_error(404)
            return
        try:
            payload = json.loads(body)
            validate_payload(payload)
        except ValueError:
            self.send_error(400)
            return
        self.server.received((auth[7:], payload, self.headers.get("Idempotency-Key")))
        self.send_response(204)
        self.end_headers()

    def log_message(self, *_):
        pass


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="Run the loopback-only Minecraft metrics ingest mock.")
    parser.add_argument("--port", type=int, default=8765)
    args = parser.parse_args()
    with ThreadingHTTPServer(("127.0.0.1", args.port), Handler) as server:
        server.received = lambda item: print(
            "Accepted destination {}: {} metrics, heartbeat={}, idempotency-key={}".format(
                "A" if item[0] == TEST_TOKEN else "B",
                len(item[1].get("metrics", {})),
                item[1].get("heartbeat", False),
                "present" if item[2] else "missing",
            ),
            flush=True,
        )
        print("READY http://127.0.0.1:{}/api/v1/monitor/ingest".format(server.server_port), flush=True)
        server.serve_forever()
