#!/usr/bin/env python3
"""Validate the compiled-in starter catalogue (fixtures/catalogue.starter.v1.json). Stdlib only.

Usage:  python3 -I tools/catalogue/check_starter.py fixtures/catalogue.starter.v1.json
        python3 -I tools/catalogue/check_starter.py --selftest

Checks (mirrors core/catalogue OneClickCatalogue + the S2 plan):
  version 1; no duplicate ids; per file: URL https://huggingface.co/<repo>/resolve/<40hex>/<file> with the
  revision equal to files[0].revision (never /main/); licence in {Apache-2.0, MIT} unless ciOnly;
  sha256 64 lowercase hex; bytes > 0; format gguf; hosts non-empty; kvBytesPerToken present;
  minRamBytes == RamRule.need(bytes, kv, 2048) rounded up to the MiB; shaSource in {hashed, hf-reported}
  and 'hashed' whenever bytes <= 1 GiB (catalogue-live hashes those fully).
"""
import copy
import json
import re
import sys

MIB = 1 << 20
GIB = 1 << 30
ALLOWED_LICENCES = {"Apache-2.0", "MIT"}
HEX40 = re.compile(r"^[0-9a-f]{40}$")
HEX64 = re.compile(r"^[0-9a-f]{64}$")
URL_RE = re.compile(r"^https://huggingface\.co/([^/]+/[^/]+)/resolve/([0-9a-f]{40})/(.+)$")


def ram_need(nbytes, kv, nctx):
    return nbytes + nctx * kv + 300 * MIB


def check(doc):
    errs = []
    if doc.get("version") != 1:
        errs.append("version must be 1, got %r" % doc.get("version"))
    ids = [m.get("id") for m in doc.get("models", [])]
    for i in set(ids):
        if ids.count(i) > 1:
            errs.append("duplicate model id %s" % i)
    if not doc.get("models"):
        errs.append("no models")
    for m in doc.get("models", []):
        mid = m.get("id", "?")
        files = m.get("files") or []
        if not files:
            errs.append("%s: no files" % mid)
            continue
        f = files[0]
        ci = bool(m.get("ciOnly"))
        if not ci and m.get("licence") not in ALLOWED_LICENCES:
            errs.append("%s: licence %r not in %s" % (mid, m.get("licence"), sorted(ALLOWED_LICENCES)))
        url = f.get("url", "")
        um = URL_RE.match(url)
        if not um:
            errs.append("%s: url %r is not https://huggingface.co/<repo>/resolve/<40hex>/<file>" % (mid, url))
        rev = f.get("revision")
        if not isinstance(rev, str) or not HEX40.match(rev):
            errs.append("%s: revision must be 40 lowercase hex" % mid)
        elif um and um.group(2) != rev:
            errs.append("%s: url revision %s != files[0].revision %s" % (mid, um.group(2), rev))
        if not HEX64.match(str(f.get("sha256", ""))):
            errs.append("%s: sha256 must be 64 lowercase hex" % mid)
        nbytes = f.get("bytes")
        if not isinstance(nbytes, int) or nbytes <= 0:
            errs.append("%s: bytes must be > 0" % mid)
        if f.get("format") != "gguf":
            errs.append("%s: format must be gguf" % mid)
        if not f.get("hosts"):
            errs.append("%s: hosts must be non-empty" % mid)
        kv = f.get("kvBytesPerToken")
        if not isinstance(kv, int) or kv <= 0:
            errs.append("%s: kvBytesPerToken missing" % mid)
        elif isinstance(nbytes, int):
            exp = -(-ram_need(nbytes, kv, 2048) // MIB) * MIB
            if m.get("minRamBytes") != exp:
                errs.append("%s: minRamBytes %r != RamRule at nCtx 2048 rounded up to MiB (%d)" % (mid, m.get("minRamBytes"), exp))
        src = f.get("shaSource")
        if src not in ("hashed", "hf-reported"):
            errs.append("%s: shaSource must be hashed|hf-reported, got %r" % (mid, src))
        elif isinstance(nbytes, int) and nbytes <= GIB and src != "hashed":
            errs.append("%s: files <= 1 GiB must be shaSource=hashed" % mid)
    return errs


def selftest(good):
    assert check(good) == [], check(good)

    def mutated(fn):
        d = copy.deepcopy(good)
        fn(d)
        return check(d)

    m0 = lambda d: d["models"][2]  # a non-ciOnly small row
    big = lambda d: next(m for m in d["models"] if m["id"] == "qwen3-8b")
    cases = {
        "main instead of revision": (lambda d: m0(d)["files"][0].update(url=m0(d)["files"][0]["url"].replace(m0(d)["files"][0]["revision"], "main")), "resolve"),
        "revision mismatch": (lambda d: m0(d)["files"][0].update(revision="b" * 40), "revision"),
        "bad licence": (lambda d: m0(d).update(licence="Llama-3.3"), "licence"),
        "null licence on non-ci": (lambda d: m0(d).pop("licence"), "licence"),
        "bad minRamBytes": (lambda d: m0(d).update(minRamBytes=m0(d)["minRamBytes"] - MIB), "minRamBytes"),
        "missing kv": (lambda d: m0(d)["files"][0].pop("kvBytesPerToken"), "kvBytesPerToken"),
        "empty hosts": (lambda d: m0(d)["files"][0].update(hosts=[]), "hosts"),
        "uppercase sha": (lambda d: m0(d)["files"][0].update(sha256=m0(d)["files"][0]["sha256"].upper()), "sha256"),
        "bad format": (lambda d: m0(d)["files"][0].update(format="bin"), "format"),
        "zero bytes": (lambda d: m0(d)["files"][0].update(bytes=0), "bytes"),
        "http url": (lambda d: m0(d)["files"][0].update(url=m0(d)["files"][0]["url"].replace("https:", "http:")), "url"),
        "other host": (lambda d: m0(d)["files"][0].update(url=m0(d)["files"][0]["url"].replace("huggingface.co", "example.com")), "url"),
        "duplicate id": (lambda d: d["models"].append(copy.deepcopy(d["models"][0])), "duplicate"),
        "version 2": (lambda d: d.update(version=2), "version"),
        "bad shaSource": (lambda d: m0(d)["files"][0].update(shaSource="trust-me"), "shaSource"),
        "small file hf-reported": (lambda d: m0(d)["files"][0].update(shaSource="hf-reported"), "<= 1 GiB"),
    }
    for name, (fn, needle) in cases.items():
        errs = mutated(fn)
        assert errs, "mutation accepted: " + name
        assert any(needle in e for e in errs), "wrong error for %s: %s" % (name, errs)
    # a big file may be hashed after hash-large; that is allowed
    assert mutated(lambda d: big(d)["files"][0].update(shaSource="hashed")) == []
    # a ciOnly row may have a null licence
    ci = next(m for m in good["models"] if m.get("ciOnly"))
    assert "licence" not in ci or ci["licence"] is None
    print("check_starter selftest OK (1 positive, %d negative controls)" % len(cases))


def main(argv):
    if not argv:
        print(__doc__, file=sys.stderr)
        return 2
    path = [a for a in argv if not a.startswith("--")]
    if not path and "--selftest" in argv:
        import os
        path = [os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", "fixtures", "catalogue.starter.v1.json")]
    if not path:
        print("path required", file=sys.stderr)
        return 2
    doc = json.load(open(path[0]))
    if "--selftest" in argv:
        selftest(doc)
        return 0
    errs = check(doc)
    for e in errs:
        print("FAIL", e)
    if errs:
        return 1
    n = len(doc["models"])
    hashed = sum(1 for m in doc["models"] if m["files"][0]["shaSource"] == "hashed")
    print("OK %s: %d models, %d hashed, %d hf-reported, all one-click rules hold" % (path[0], n, hashed, n - hashed))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
