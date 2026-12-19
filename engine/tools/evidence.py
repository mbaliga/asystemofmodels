#!/usr/bin/env python3
"""Append one asom.evidence/1 line (step S2) to evidence.jsonl. Python 3 standard library only.

  evidence.py --out evidence.jsonl --platform linux --level E4 --job desktop --artifact NAME [--runner ubuntu-24.04] [--arch x86_64]
  evidence.py --selftest

sha comes from GITHUB_SHA. Levels: E0 unit, E1 unsigned native build, E4 real inference on the runner CPU
(VIRTUALIZED - NOT DEVICE EVIDENCE). Platforms: linux, windows, macos, android.
"""
import json
import os
import platform
import sys

LEVELS = {"E0", "E1", "E4"}
PLATFORMS = {"linux", "windows", "macos", "android"}
KEYS = ["schema", "platform", "step", "level", "sha", "workflow", "job", "runner", "arch", "artifact"]


def build_line(platform_name, level, job, artifact, runner, arch, sha):
    if platform_name not in PLATFORMS:
        raise ValueError("platform must be one of %s" % sorted(PLATFORMS))
    if level not in LEVELS:
        raise ValueError("level must be one of %s" % sorted(LEVELS))
    doc = {"schema": "asom.evidence/1", "platform": platform_name, "step": "S2", "level": level, "sha": sha,
           "workflow": "engine-native", "job": job, "runner": runner, "arch": arch, "artifact": artifact}
    return json.dumps({k: doc[k] for k in KEYS}, separators=(",", ":"))


def selftest():
    doc = json.loads(build_line("linux", "E4", "desktop", "a", "ubuntu-24.04", "x86_64", "abc"))
    assert list(doc) == KEYS and doc["step"] == "S2" and doc["workflow"] == "engine-native"
    for bad in (("plan9", "E4"), ("linux", "E3")):
        try:
            build_line(bad[0], bad[1], "j", "a", "r", "x", "s")
        except ValueError:
            continue
        raise AssertionError("bad value accepted: %s" % (bad,))
    print("evidence selftest OK")


def main(argv):
    if argv[:1] == ["--selftest"]:
        selftest()
        return 0
    a, i = {}, 0
    while i < len(argv):
        if argv[i].startswith("--") and i + 1 < len(argv):
            a[argv[i][2:]] = argv[i + 1]; i += 2
        else:
            print(__doc__, file=sys.stderr)
            return 2
    for k in ("out", "platform", "level", "job", "artifact"):
        if k not in a:
            print("missing --%s" % k, file=sys.stderr)
            return 2
    machine = platform.machine().lower()
    arch = a.get("arch") or ("aarch64" if machine in ("arm64", "aarch64") else "x86_64")
    line = build_line(a["platform"], a["level"], a["job"], a["artifact"], a.get("runner", os.environ.get("RUNNER_NAME", "local")),
                      arch, os.environ.get("GITHUB_SHA", "local"))
    with open(a["out"], "a") as f:
        f.write(line + "\n")
    print(line)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
