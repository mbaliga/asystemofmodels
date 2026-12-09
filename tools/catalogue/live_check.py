#!/usr/bin/env python3
"""catalogue-live helper (CI egress only; never part of the app). Stdlib only.

  python3 -I tools/catalogue/live_check.py head   <starter.json>         HEAD every URL, compare x-linked-size/etag + redirect host
  python3 -I tools/catalogue/live_check.py hash   <starter.json> [--max-bytes N]   fully download + sha256 files <= N bytes (default 1 GiB)
  python3 -I tools/catalogue/live_check.py list   <starter.json> --over N            print "id url sha bytes" for files > N bytes
  python3 -I tools/catalogue/live_check.py --selftest

This runs in GitHub Actions to keep the committed pins honest. It is CI network egress, not app egress: the app has
no catalogue refresh and no upload path (CATALOGUE_URL is OWNER-FILL, OD-17). Exit non-zero on any mismatch.
"""
import fnmatch
import hashlib
import json
import sys
import urllib.error
import urllib.parse
import urllib.request

GIB = 1 << 30


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *a, **k):
        return None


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


def head(url):
    """First response only (redirects not followed). Returns (status, headers dict lower-cased)."""
    opener = urllib.request.build_opener(NoRedirect)
    req = urllib.request.Request(url, method="HEAD", headers={"User-Agent": "asom-catalogue-live"})
    try:
        with opener.open(req, timeout=60) as r:
            return r.status, {k.lower(): v for k, v in r.headers.items()}
    except urllib.error.HTTPError as e:
        return e.code, {k.lower(): v for k, v in e.headers.items()}


def rows(path):
    doc = json.load(open(path))
    for m in doc["models"]:
        f = m["files"][0]
        yield m["id"], f


def cmd_head(path):
    bad = 0
    for mid, f in rows(path):
        status, h = head(f["url"])
        loc = h.get("location", "")
        host = urllib.parse.urlparse(loc).hostname or ""
        size = h.get("x-linked-size", "")
        etag = h.get("x-linked-etag", "").strip('"')
        problems = []
        if status not in (200, 302):
            problems.append("status %s" % status)
        if size != str(f["bytes"]):
            problems.append("x-linked-size %r != %d" % (size, f["bytes"]))
        if etag != f["sha256"]:
            problems.append("x-linked-etag %r != pinned sha256" % etag)
        if loc and not host_allowed(host, f["hosts"]):
            problems.append("redirect host %r not in allow-list %s" % (host, f["hosts"]))
        print("%-30s status=%s size=%s etag=%s.. redirect-host=%s allow-list=%s %s" % (
            mid, status, size, etag[:12], host or "-", host_allowed(host, f["hosts"]) if host else "n/a",
            "OK" if not problems else "FAIL " + "; ".join(problems)))
        bad += bool(problems)
    print("HEAD check: %d problem rows" % bad)
    return 1 if bad else 0


def cmd_hash(path, max_bytes):
    bad = 0
    for mid, f in rows(path):
        if f["bytes"] > max_bytes:
            print("%-30s NOT HASHED (%d bytes > %d): HF-reported etag only" % (mid, f["bytes"], max_bytes))
            continue
        req = urllib.request.Request(f["url"], headers={"User-Agent": "asom-catalogue-live", "Cache-Control": "no-cache"})
        h = hashlib.sha256()
        n = 0
        with urllib.request.urlopen(req, timeout=120) as r:
            while True:
                b = r.read(1 << 20)
                if not b:
                    break
                h.update(b)
                n += len(b)
        ok = h.hexdigest() == f["sha256"] and n == f["bytes"]
        print("%-30s bytes=%d sha256=%s %s" % (mid, n, h.hexdigest(), "MATCH" if ok else "MISMATCH (pinned %s, %d bytes)" % (f["sha256"], f["bytes"])))
        bad += (not ok)
    return 1 if bad else 0


def cmd_list(path, over):
    for mid, f in rows(path):
        if f["bytes"] > over:
            print(mid, f["url"], f["sha256"], f["bytes"])
    return 0


def selftest():
    pats = ["huggingface.co", "*.hf.co"]
    assert host_allowed("huggingface.co", pats)
    assert host_allowed("us.aws.cdn.hf.co", pats)
    assert not host_allowed("hf.co", pats)
    assert not host_allowed("evilhf.co", pats)
    assert not host_allowed("hf.co.evil.com", pats)
    assert not host_allowed("", pats)
    print("live_check selftest OK (6 allow-list controls)")
    return 0


def main(argv):
    if argv[:1] == ["--selftest"]:
        return selftest()
    if len(argv) < 2:
        print(__doc__, file=sys.stderr)
        return 2
    cmd, path = argv[0], argv[1]
    if cmd == "head":
        return cmd_head(path)
    if cmd == "hash":
        mb = GIB
        if "--max-bytes" in argv:
            mb = int(argv[argv.index("--max-bytes") + 1])
        return cmd_hash(path, mb)
    if cmd == "list":
        return cmd_list(path, int(argv[argv.index("--over") + 1]))
    print(__doc__, file=sys.stderr)
    return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
