#!/usr/bin/env python3
"""TEST ONLY (labelled): the fleet's MOCK OpenAI-compatible provider. Standard library only.

    mock_provider.py --port 8080 --log <headers.jsonl> [--host 127.0.0.1]

It answers POST /v1/chat/completions with a canned completion (JSON, or an SSE stream when the request says "stream": true) and appends ONE JSON line per request to the
log: time, method, path, every request header (name lower-cased, value as received) and the body SIZE and a SHA-256 of the body, never the body. The log is the key-leak
positive control: fleet_assert.py greps it for the dummy key, which must be there (A's own key, in A's Authorization header) and in no file of any node.

The dummy key is a generated fake; this process holds no real key and talks to nothing. HTTP/1.0 (one request per connection) so no keep-alive connection outlives a request.
"""
import hashlib
import json
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

ANSWER = ["canned ", "mock ", "provider ", "answer"]


def make_handler(log_path):
    lock = threading.Lock()

    class H(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.0"

        def log_message(self, *_a):  # no access log on stderr: the JSONL file is the record
            pass

        def do_POST(self):
            n = int(self.headers.get("Content-Length") or 0)
            body = self.rfile.read(n) if n else b""
            line = {"ts": int(time.time() * 1000), "method": "POST", "client": self.client_address[0], "path": self.path, "headers": {k.lower(): v for k, v in self.headers.items()}, "bodyBytes": len(body), "bodySha256": hashlib.sha256(body).hexdigest()}
            with lock, open(log_path, "a", encoding="utf-8") as f:
                f.write(json.dumps(line) + "\n")
            try:
                req = json.loads(body.decode("utf-8") or "{}")
            except ValueError:
                req = {}
            if not self.path.endswith("/chat/completions"):
                self.send_response(404)
                self.end_headers()
                return
            model = req.get("model", "mock")
            usage = {"prompt_tokens": 7, "completion_tokens": len(ANSWER), "total_tokens": 7 + len(ANSWER)}
            if req.get("stream") is True:
                self.send_response(200)
                self.send_header("Content-Type", "text/event-stream")
                self.end_headers()
                for w in ANSWER:
                    self.wfile.write(("data: " + json.dumps({"id": "mock", "object": "chat.completion.chunk", "model": model, "choices": [{"index": 0, "delta": {"content": w}}]}) + "\n\n").encode())
                    self.wfile.flush()
                self.wfile.write(("data: " + json.dumps({"id": "mock", "object": "chat.completion.chunk", "model": model, "choices": [], "usage": usage}) + "\n\n").encode())
                self.wfile.write(b"data: [DONE]\n\n")
            else:
                out = json.dumps({"id": "mock", "object": "chat.completion", "model": model, "choices": [{"index": 0, "message": {"role": "assistant", "content": "".join(ANSWER)}, "finish_reason": "stop"}], "usage": usage}).encode()
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(out)))
                self.end_headers()
                self.wfile.write(out)

    return H


def main(argv):
    port = int(argv[argv.index("--port") + 1]) if "--port" in argv else 8080
    log = argv[argv.index("--log") + 1]
    open(log, "a").close()
    host = argv[argv.index("--host") + 1] if "--host" in argv else "0.0.0.0"  # the fleet container listens on its internal address; a local run passes 127.0.0.1
    srv = ThreadingHTTPServer((host, port), make_handler(log))
    print(f"mock provider (TEST ONLY) on :{port}, log {log}", flush=True)
    srv.serve_forever()


if __name__ == "__main__":
    main(sys.argv[1:])
