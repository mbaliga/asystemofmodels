#!/usr/bin/env python3
"""Write Artifacts/manifest.json (or watch-manifest.json) for an xcframework. Standard library only.

  make_manifest.py xcframework --lock engine/llama.lock --xcframework <dir> --out <file> [--options <file>]
  make_manifest.py watch --lock engine/llama.lock --xcframework <dir> --out <file> [--status <json>]
  make_manifest.py --selftest

The manifest records the lock commit and tree, the slices from the xcframework's Info.plist and the sha256 of
every slice binary, so a downloaded artifact can be tied to the exact engine pin.
"""
import hashlib
import json
import os
import plistlib
import sys
import tempfile


def sha256_of(path):
    h = hashlib.sha256()
    with open(os.path.realpath(path), "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def slices(xcf):
    with open(os.path.join(xcf, "Info.plist"), "rb") as f:
        info = plistlib.load(f)
    out = []
    for lib in info.get("AvailableLibraries", []):
        ident = lib["LibraryIdentifier"]
        lib_path = lib["LibraryPath"]
        base = os.path.join(xcf, ident, lib_path)
        if lib_path.endswith(".framework"):
            name = os.path.splitext(os.path.basename(lib_path))[0]
            binary = os.path.join(base, name)
        else:
            binary = base
        if not os.path.exists(binary):
            raise SystemExit("slice binary missing: %s" % binary)
        out.append({
            "identifier": ident,
            "platform": lib.get("SupportedPlatform"),
            "variant": lib.get("SupportedPlatformVariant"),
            "architectures": lib.get("SupportedArchitectures"),
            "binary": os.path.relpath(binary, xcf),
            "bytes": os.path.getsize(os.path.realpath(binary)),
            "sha256": sha256_of(binary),
        })
    if not out:
        raise SystemExit("no slices listed in %s/Info.plist" % xcf)
    return sorted(out, key=lambda s: s["identifier"])


def build(kind, lock_path, xcf, options_path=None, status_path=None):
    with open(lock_path) as f:
        lock = json.load(f)
    doc = {
        "schema": "asom.engine-manifest/1",
        "kind": kind,
        "engine": {"tag": lock["tag"], "commit": lock["commit"], "tree": lock["tree"], "licence": lock["licence"]},
        "unsigned": True,
        "slices": slices(xcf),
    }
    if options_path and os.path.exists(options_path):
        with open(options_path) as f:
            doc["cmakeOptionsVerified"] = [ln.strip() for ln in f if ln.strip()]
    if status_path and os.path.exists(status_path):
        with open(status_path) as f:
            doc["status"] = json.load(f)
    return doc


def selftest():
    with tempfile.TemporaryDirectory() as td:
        xcf = os.path.join(td, "T.xcframework")
        os.makedirs(os.path.join(xcf, "watchos-arm64"))
        lib = os.path.join(xcf, "watchos-arm64", "libT.a")
        with open(lib, "wb") as f:
            f.write(b"abc")
        with open(os.path.join(xcf, "Info.plist"), "wb") as f:
            plistlib.dump({"AvailableLibraries": [{"LibraryIdentifier": "watchos-arm64", "LibraryPath": "libT.a",
                                                   "SupportedPlatform": "watchos", "SupportedArchitectures": ["arm64"]}]}, f)
        lock = os.path.join(td, "lock.json")
        with open(lock, "w") as f:
            json.dump({"tag": "t", "commit": "c" * 40, "tree": "d" * 40, "licence": "MIT"}, f)
        doc = build("watch", lock, xcf)
        assert doc["slices"][0]["sha256"] == hashlib.sha256(b"abc").hexdigest(), doc
        assert doc["slices"][0]["bytes"] == 3 and doc["engine"]["tree"] == "d" * 40
        # negative control: a listed slice whose binary is missing must fail
        os.remove(lib)
        try:
            build("watch", lock, xcf)
        except SystemExit:
            print("make_manifest selftest OK")
            return 0
        print("SELFTEST FAIL: missing binary was accepted")
        return 1


def main(argv):
    if argv == ["--selftest"]:
        return selftest()
    if not argv or argv[0] not in ("xcframework", "watch"):
        print(__doc__, file=sys.stderr)
        return 2
    opts = {}
    i = 1
    while i < len(argv):
        if argv[i].startswith("--") and i + 1 < len(argv):
            opts[argv[i][2:]] = argv[i + 1]
            i += 2
        else:
            print(__doc__, file=sys.stderr)
            return 2
    for k in ("lock", "xcframework", "out"):
        if k not in opts:
            print("missing --%s" % k, file=sys.stderr)
            return 2
    doc = build(argv[0], opts["lock"], opts["xcframework"], opts.get("options"), opts.get("status"))
    with open(opts["out"], "w") as f:
        json.dump(doc, f, indent=2, sort_keys=True)
        f.write("\n")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
