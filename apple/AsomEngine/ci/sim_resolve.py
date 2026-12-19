#!/usr/bin/env python3
"""Resolve (or create) one iOS/iPadOS simulator for the ios-sim job. Python 3 standard library only.

  sim_resolve.py iphone|ipad            run xcrun simctl, create the device when absent, print KEY=VALUE lines
  sim_resolve.py iphone|ipad --json D R T   read simctl devices/runtimes/devicetypes JSON files (no xcrun, no create)
  sim_resolve.py --selftest

Output (stdout): SIM_UDID, SIM_NAME, SIM_OS (for example 26.5), SIM_CREATED (0 or 1).
Exit 3 and an explicit "BLOCKED(infrastructure)" message on stderr when the runner has no usable iOS simulator
runtime (or no device type for the kind): that is an infrastructure fact, never a green result.
"""
import json
import re
import subprocess
import sys

KINDS = {"iphone": "iPhone", "ipad": "iPad"}
EXIT_BLOCKED = 3


def version_of_key(key):
    m = re.search(r"SimRuntime\.iOS-([0-9]+(?:-[0-9]+)*)$", key)
    return tuple(int(p) for p in m.group(1).split("-")) if m else None


def newest_runtime(runtimes_doc):
    best = None
    for r in runtimes_doc.get("runtimes", []):
        if r.get("platform") != "iOS" or r.get("isAvailable", True) is False:
            continue
        ver = version_of_key(str(r.get("identifier", "")))
        if ver is None:
            continue
        if best is None or ver > best[0]:
            best = (ver, str(r["identifier"]))
    return best


def existing_device(devices_doc, kind, runtime_id):
    """Devices of this kind on exactly this runtime; name order, so the pick is deterministic."""
    pool = [d for d in devices_doc.get("devices", {}).get(runtime_id, [])
            if d.get("isAvailable", True) is not False and str(d.get("name", "")).startswith(KINDS[kind])]
    pool.sort(key=lambda d: str(d["name"]))
    return pool[0] if pool else None


def device_type(types_doc, kind):
    pool = sorted((t for t in types_doc.get("devicetypes", []) if str(t.get("name", "")).startswith(KINDS[kind])),
                  key=lambda t: str(t["name"]))
    return pool[0] if pool else None


def plan(devices_doc, runtimes_doc, types_doc, kind):
    """-> ('use', device, os) | ('create', type, os, runtime_id) | ('blocked', reason)."""
    rt = newest_runtime(runtimes_doc)
    if rt is None:
        found = [str(r.get("name")) for r in runtimes_doc.get("runtimes", [])]
        return ("blocked", "no available iOS simulator runtime on this runner (runtimes: %s)" % (", ".join(found) or "none"))
    ver, rid = rt
    os_text = ".".join(str(p) for p in ver)
    dev = existing_device(devices_doc, kind, rid)
    if dev is not None:
        return ("use", dev, os_text)
    t = device_type(types_doc, kind)
    if t is None:
        return ("blocked", "iOS %s runtime has no %s device and no %s device type exists to create one" % (os_text, kind, kind))
    return ("create", t, os_text, rid)


def xcrun_json(*args):
    out = subprocess.run(["xcrun", "simctl", "list", "-j"] + list(args), check=True, capture_output=True, text=True).stdout
    return json.loads(out)


def emit(udid, name, os_text, created):
    print("SIM_UDID=%s\nSIM_NAME=%s\nSIM_OS=%s\nSIM_CREATED=%d" % (udid, name, os_text, created))


def blocked(reason):
    print("BLOCKED(infrastructure): %s" % reason, file=sys.stderr)
    return EXIT_BLOCKED


def selftest():
    rt = {"runtimes": [
        {"platform": "iOS", "identifier": "com.apple.CoreSimulator.SimRuntime.iOS-18-2", "name": "iOS 18.2", "isAvailable": True},
        {"platform": "iOS", "identifier": "com.apple.CoreSimulator.SimRuntime.iOS-18-10", "name": "iOS 18.10", "isAvailable": True},
        {"platform": "iOS", "identifier": "com.apple.CoreSimulator.SimRuntime.iOS-19-0", "name": "iOS 19.0", "isAvailable": False},
        {"platform": "watchOS", "identifier": "com.apple.CoreSimulator.SimRuntime.watchOS-26-0", "name": "watchOS 26.0", "isAvailable": True}]}
    types = {"devicetypes": [{"name": "iPad Pro", "identifier": "T-PAD"}, {"name": "iPhone 16", "identifier": "T-PHONE"}]}
    new = "com.apple.CoreSimulator.SimRuntime.iOS-18-10"
    old = "com.apple.CoreSimulator.SimRuntime.iOS-18-2"
    devs = {"devices": {old: [{"name": "iPhone 15", "udid": "OLD"}],
                        new: [{"name": "iPad mini", "udid": "PAD", "isAvailable": True}, {"name": "iPhone Gone", "udid": "GONE", "isAvailable": False}]}}
    bad = []
    p = plan(devs, rt, types, "ipad")
    if p[0] != "use" or p[1]["udid"] != "PAD" or p[2] != "18.10":
        bad.append("ipad should use PAD on 18.10 (numeric compare): %r" % (p,))
    p = plan(devs, rt, types, "iphone")
    if p[0] != "create" or p[1]["identifier"] != "T-PHONE" or p[3] != new:
        bad.append("iphone must be created on the newest runtime, not borrowed from an older one: %r" % (p,))
    p = plan(devs, {"runtimes": [rt["runtimes"][3]]}, types, "iphone")
    if p[0] != "blocked" or "no available iOS simulator runtime" not in p[1]:
        bad.append("no iOS runtime must be blocked: %r" % (p,))
    p = plan({"devices": {}}, {"runtimes": []}, types, "ipad")
    if p[0] != "blocked":
        bad.append("empty runtimes must be blocked: %r" % (p,))
    p = plan({"devices": {}}, {"runtimes": [rt["runtimes"][0]]}, {"devicetypes": []}, "ipad")
    if p[0] != "blocked" or "device type" not in p[1]:
        bad.append("no device type must be blocked: %r" % (p,))
    if bad:
        print("\n".join("SELFTEST FAIL: " + b for b in bad))
        return 1
    print("selftest ok")
    return 0


def main(argv):
    if argv == ["--selftest"]:
        return selftest()
    if not argv or argv[0] not in KINDS:
        print(__doc__, file=sys.stderr)
        return 2
    kind = argv[0]
    if len(argv) == 5 and argv[1] == "--json":
        docs = [json.load(open(p, encoding="utf-8")) for p in argv[2:5]]
        p = plan(docs[0], docs[1], docs[2], kind)
        if p[0] == "blocked":
            return blocked(p[1])
        if p[0] == "use":
            emit(p[1]["udid"], p[1]["name"], p[2], 0)
        else:
            emit("(would create)", p[1]["name"], p[2], 1)
        return 0
    if len(argv) != 1:
        print(__doc__, file=sys.stderr)
        return 2
    p = plan(xcrun_json("devices", "available"), xcrun_json("runtimes"), xcrun_json("devicetypes"), kind)
    if p[0] == "blocked":
        return blocked(p[1])
    if p[0] == "use":
        emit(p[1]["udid"], p[1]["name"], p[2], 0)
        return 0
    _, t, os_text, rid = p
    name = "asom-ci-%s" % t["name"]
    udid = subprocess.run(["xcrun", "simctl", "create", name, t["identifier"], rid], check=True, capture_output=True, text=True).stdout.strip()
    emit(udid, name, os_text, 1)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
