#!/usr/bin/env python3
"""Pick a simulator UDID from `xcrun simctl list -j devices available`. Python 3 standard library only.

  pick_sim.py iphone|ipad|watch           run xcrun and print one UDID
  pick_sim.py iphone|ipad|watch --json F  read the simctl JSON from file F ("-" is stdin)
  pick_sim.py --selftest

The newest runtime of the right platform wins (compared as a version tuple, not as text); within it,
devices are taken in name order, so the choice is deterministic. When nothing matches, the full list of
runtimes and devices is printed to stderr and the exit status is 1.
"""
import json
import re
import subprocess
import sys

PLATFORMS = {
    # kind: (runtime platform name, device name prefix)
    "iphone": ("iOS", "iPhone"),
    "ipad": ("iOS", "iPad"),
    "watch": ("watchOS", "Apple Watch"),
}


def runtime_parts(key):
    """'com.apple.CoreSimulator.SimRuntime.iOS-18-2' -> ('iOS', (18, 2)); None if it does not parse."""
    m = re.search(r"SimRuntime\.([A-Za-z]+)-([0-9]+(?:-[0-9]+)*)$", key)
    if not m:
        return None
    return m.group(1), tuple(int(p) for p in m.group(2).split("-"))


def pick(doc, kind):
    platform, prefix = PLATFORMS[kind]
    candidates = []
    for key, devices in doc.get("devices", {}).items():
        parts = runtime_parts(key)
        if parts is None or parts[0] != platform:
            continue
        for dev in devices:
            if dev.get("isAvailable", True) is False:
                continue
            if str(dev.get("name", "")).startswith(prefix):
                candidates.append((parts[1], str(dev["name"]), str(dev["udid"]), key))
    if not candidates:
        return None
    newest = max(c[0] for c in candidates)
    pool = sorted(c for c in candidates if c[0] == newest)
    return pool[0]


def describe(doc):
    lines = []
    for key in sorted(doc.get("devices", {})):
        names = [d.get("name", "?") for d in doc["devices"][key]]
        lines.append("  %s: %s" % (key, ", ".join(names) if names else "(no devices)"))
    return "\n".join(lines) if lines else "  (no runtimes listed)"


def selftest():
    sample = {
        "devices": {
            "com.apple.CoreSimulator.SimRuntime.iOS-17-5": [
                {"name": "iPhone 15", "udid": "A-OLD", "isAvailable": True},
            ],
            "com.apple.CoreSimulator.SimRuntime.iOS-18-10": [
                {"name": "iPhone 16", "udid": "B-NEW", "isAvailable": True},
                {"name": "iPad Pro 11-inch", "udid": "C-IPAD", "isAvailable": True},
            ],
            "com.apple.CoreSimulator.SimRuntime.iOS-18-2": [
                {"name": "iPhone 16 Pro", "udid": "D-MID", "isAvailable": True},
            ],
            "com.apple.CoreSimulator.SimRuntime.watchOS-11-0": [
                {"name": "Apple Watch Series 10 (46mm)", "udid": "E-WATCH", "isAvailable": True},
                {"name": "Apple Watch Ultra 2 (49mm)", "udid": "F-GONE", "isAvailable": False},
            ],
            "com.apple.CoreSimulator.SimRuntime.tvOS-18-0": [
                {"name": "Apple TV", "udid": "G-TV", "isAvailable": True},
            ],
        }
    }
    failures = []
    got = pick(sample, "iphone")
    if not got or got[2] != "B-NEW":
        failures.append("iphone should pick 18.10 over 18.2 (numeric compare): %r" % (got,))
    got = pick(sample, "ipad")
    if not got or got[2] != "C-IPAD":
        failures.append("ipad: %r" % (got,))
    got = pick(sample, "watch")
    if not got or got[2] != "E-WATCH":
        failures.append("watch should skip unavailable devices: %r" % (got,))
    if pick({"devices": {}}, "watch") is not None:
        failures.append("empty list must give None")
    if pick({"devices": {"com.apple.CoreSimulator.SimRuntime.iOS-18-0": [{"name": "iPad mini", "udid": "X"}]}}, "iphone") is not None:
        failures.append("an iPad must not satisfy an iphone request")
    if failures:
        for f in failures:
            print("SELFTEST FAIL: " + f)
        return 1
    print("selftest ok")
    return 0


def main(argv):
    if argv == ["--selftest"]:
        return selftest()
    if not argv or argv[0] not in PLATFORMS:
        print(__doc__, file=sys.stderr)
        return 2
    kind = argv[0]
    if len(argv) == 3 and argv[1] == "--json":
        raw = sys.stdin.read() if argv[2] == "-" else open(argv[2], "r", encoding="utf-8").read()
    elif len(argv) == 1:
        raw = subprocess.run(
            ["xcrun", "simctl", "list", "-j", "devices", "available"],
            check=True, capture_output=True, text=True,
        ).stdout
    else:
        print(__doc__, file=sys.stderr)
        return 2
    doc = json.loads(raw)
    chosen = pick(doc, kind)
    if chosen is None:
        print("pick_sim: no available %s simulator. Runtimes and devices on this machine:" % kind, file=sys.stderr)
        print(describe(doc), file=sys.stderr)
        return 1
    print("pick_sim: %s -> %s (%s, %s)" % (kind, chosen[2], chosen[1], chosen[3]), file=sys.stderr)
    print(chosen[2])
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
