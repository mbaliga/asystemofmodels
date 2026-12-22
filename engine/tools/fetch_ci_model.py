#!/usr/bin/env python3
"""CI PLUMBING, NOT THE PRODUCT DOWNLOADER. Python 3 standard library only.

Downloads one model entry of fixtures/catalogue.starter.v1.json by id into a cache directory and verifies size and sha256,
so the engine conformance tests can run on a CI runner. The product downloader is core/catalogue's ModelDownloader (resumable,
ledgered, consent-gated); this script is neither and is never shipped.

  python3 -I engine/tools/fetch_ci_model.py --id stories260k --cache-dir <dir> [--catalogue fixtures/catalogue.starter.v1.json]
  python3 -I engine/tools/fetch_ci_model.py --sha256-of --id stories260k          (print the pinned sha256, for a cache key)
  python3 -I engine/tools/fetch_ci_model.py --selftest

Result layout (the same names as core/catalogue's ModelLayout, so <dir> is a ModelLayout root):
  <dir>/<id>/weights.gguf   <dir>/<id>/verified.json
Every URL and every redirect hop must be https and match the entry's `hosts`. A file whose size or sha256 differs from the
catalogue pin is deleted and the script fails.
"""
import hashlib
import json
import os
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, HTTPServer

HERE = os.path.dirname(os.path.abspath(__file__))
DEFAULT_CATALOGUE = os.path.join(HERE, "..", "..", "fixtures", "catalogue.starter.v1.json")


def host_allowed(host, patterns):
    host = host.lower()
    for p in patterns:
        p = p.lower()
        if p.startswith("*."):
            if host.endswith(p[1:]) and len(host) > len(p) - 1:
                return True
        elif host == p:
            return True
    return False


class GuardedRedirect(urllib.request.HTTPRedirectHandler):
    def __init__(self, patterns, allow_http_loopback):
        self.patterns = patterns
        self.allow_http_loopback = allow_http_loopback

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        check_url(newurl, self.patterns, self.allow_http_loopback)
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def check_url(url, patterns, allow_http_loopback=False):
    u = urllib.parse.urlparse(url)
    if u.scheme == "http" and allow_http_loopback and u.hostname in ("127.0.0.1", "localhost"):
        return
    if u.scheme != "https":
        raise SystemExit("refused: %s is not https" % url)
    if not host_allowed(u.hostname or "", patterns):
        raise SystemExit("refused: host %s is not in the entry's hosts %s" % (u.hostname, patterns))


def load_entry(catalogue_path, model_id):
    with open(catalogue_path) as f:
        cat = json.load(f)
    for m in cat["models"]:
        if m["id"] == model_id:
            if not m.get("files"):
                raise SystemExit("model %s has no files" % model_id)
            return m, m["files"][0]
    raise SystemExit("model id %r is not in %s" % (model_id, catalogue_path))


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def fetch(catalogue_path, model_id, cache_dir, allow_http_loopback=False):
    entry, file = load_entry(catalogue_path, model_id)
    d = os.path.join(cache_dir, model_id)
    weights = os.path.join(d, "weights.gguf")
    verified = os.path.join(d, "verified.json")
    if os.path.isfile(weights) and os.path.isfile(verified) and os.path.getsize(weights) == file["bytes"] \
            and sha256_file(weights) == file["sha256"]:
        print("cached  %s (%d bytes, sha256 ok)" % (weights, file["bytes"]))
        return weights
    os.makedirs(d, exist_ok=True)
    check_url(file["url"], file.get("hosts", []), allow_http_loopback)
    opener = urllib.request.build_opener(GuardedRedirect(file.get("hosts", []), allow_http_loopback))
    part = weights + ".part"
    h = hashlib.sha256()
    n = 0
    req = urllib.request.Request(file["url"], headers={"User-Agent": "asom-ci-model-fetch", "Accept-Encoding": "identity"})
    try:
        with opener.open(req, timeout=60) as r, open(part, "wb") as out:
            while True:
                chunk = r.read(1 << 20)
                if not chunk:
                    break
                out.write(chunk)
                h.update(chunk)
                n += len(chunk)
    except urllib.error.URLError as e:
        raise SystemExit("download failed: %s" % e)
    if n != file["bytes"] or h.hexdigest() != file["sha256"]:
        os.remove(part)
        raise SystemExit("verification FAILED for %s: got %d bytes sha256 %s, pinned %d bytes sha256 %s"
                         % (model_id, n, h.hexdigest(), file["bytes"], file["sha256"]))
    os.replace(part, weights)
    with open(verified, "w") as f:
        json.dump({"modelId": model_id, "sha256": file["sha256"], "bytes": file["bytes"], "revision": file.get("revision"),
                   "verifiedAt": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())}, f)
    print("fetched %s (%d bytes, sha256 verified against the catalogue pin)" % (weights, n))
    return weights


def selftest():
    payload = os.urandom(5000)
    sha = hashlib.sha256(payload).hexdigest()

    class H(BaseHTTPRequestHandler):
        def do_GET(self):
            if self.path == "/redirect":
                self.send_response(302)
                self.send_header("Location", "http://evil.example.invalid/x")
                self.end_headers()
                return
            self.send_response(200)
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

        def log_message(self, *a):
            pass

    srv = HTTPServer(("127.0.0.1", 0), H)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    base = "http://127.0.0.1:%d" % srv.server_address[1]
    with tempfile.TemporaryDirectory() as td:
        def catalogue(url, bytes_=len(payload), sha_=sha, hosts=("127.0.0.1",)):
            p = os.path.join(td, "cat.json")
            with open(p, "w") as f:
                json.dump({"models": [{"id": "m", "files": [{"url": url, "sha256": sha_, "bytes": bytes_, "hosts": list(hosts)}]}]}, f)
            return p

        cache = os.path.join(td, "cache")
        w = fetch(catalogue(base + "/ok"), "m", cache, allow_http_loopback=True)
        assert os.path.getsize(w) == len(payload) and os.path.isfile(os.path.join(cache, "m", "verified.json"))
        fetch(catalogue(base + "/ok"), "m", cache, allow_http_loopback=True)  # cache hit path
        def expect_fail(label, fn, needle):
            try:
                fn()
            except SystemExit as e:
                assert needle in str(e), (label, str(e))
                return
            raise AssertionError(label + " was accepted")
        expect_fail("wrong sha", lambda: fetch(catalogue(base + "/ok", sha_="0" * 64), "m", os.path.join(td, "c2"), True), "verification FAILED")
        expect_fail("wrong size", lambda: fetch(catalogue(base + "/ok", bytes_=1), "m", os.path.join(td, "c3"), True), "verification FAILED")
        assert not os.path.exists(os.path.join(td, "c2", "m", "weights.gguf")), "a failed download must not leave weights"
        expect_fail("plain http", lambda: fetch(catalogue(base + "/ok"), "m", os.path.join(td, "c4"), False), "not https")
        expect_fail("host not allowed", lambda: fetch(catalogue("https://example.com/x", hosts=("huggingface.co",)), "m", os.path.join(td, "c5"), False), "not in the entry's hosts")
        expect_fail("redirect to another host", lambda: fetch(catalogue(base + "/redirect"), "m", os.path.join(td, "c6"), True), "refused")
        expect_fail("unknown id", lambda: fetch(catalogue(base + "/ok"), "nope", os.path.join(td, "c7"), True), "not in")
    srv.shutdown()
    assert host_allowed("cas-bridge.xethub.hf.co", ["huggingface.co", "*.hf.co"]) and not host_allowed("hf.co", ["*.hf.co"])
    print("fetch_ci_model selftest OK (1 positive, 1 cache hit, 6 negative controls)")


def main(argv):
    if argv[:1] == ["--selftest"]:
        selftest()
        return 0
    args, flags, i = {}, set(), 0
    while i < len(argv):
        if argv[i] == "--sha256-of":
            flags.add("sha"); i += 1
        elif argv[i].startswith("--") and i + 1 < len(argv):
            args[argv[i][2:]] = argv[i + 1]; i += 2
        else:
            print(__doc__, file=sys.stderr)
            return 2
    if "id" not in args:
        print(__doc__, file=sys.stderr)
        return 2
    cat = args.get("catalogue", DEFAULT_CATALOGUE)
    if "sha" in flags:
        print(load_entry(cat, args["id"])[1]["sha256"])
        return 0
    if "cache-dir" not in args:
        print(__doc__, file=sys.stderr)
        return 2
    fetch(cat, args["id"], args["cache-dir"])
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
