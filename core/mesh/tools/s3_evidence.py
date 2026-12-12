#!/usr/bin/env python3
"""Append one asom.evidence/1 line (step S3) to evidence.jsonl. Python 3 standard library only.

  s3_evidence.py --out evidence.jsonl --platform linux --level E0 --job jvm --artifact NAME [--runner ubuntu-24.04] [--arch x86_64]
  s3_evidence.py --selftest

The shape is engine/tools/evidence.py's with step S3. sha comes from GITHUB_SHA. Level E0 is a hosted-VM unit/CI run; this package has no
device row and never claims one.
"""
import json
import os
import platform
import sys

LEVELS = {"E0"}
PLATFORMS = {"linux", "windows", "macos"}
KEYS = ["schema", "platform", "step", "level", "sha", "workflow", "job", "runner", "arch", "artifact"]


def build_line(platform_name, level, job, artifact, runner, arch, sha):
    if platform_name not in PLATFORMS:
        raise ValueError("platform must be one of %s" % sorted(PLATFORMS))
    if level not in LEVELS:
        raise ValueError("level must be one of %s" % sorted(LEVELS))
    doc = {"schema": "asom.evidence/1", "platform": platform_name, "step": "S3", "level": level, "sha": sha,
           "workflow": "s3-mesh-core", "job": job, "runner": runner, "arch": arch, "artifact": artifact}
    return json.dumps({k: doc[k] for k in KEYS}, separators=(",", ":"))


def selftest():
    doc = json.loads(build_line("linux", "E0", "jvm", "a", "ubuntu-24.04", "x86_64", "abc"))
    assert list(doc) == KEYS and doc["step"] == "S3" and doc["workflow"] == "s3-mesh-core"
    for bad in (("plan9", "E0"), ("linux", "E4"), ("linux", "E3")):
        try:
            build_line(bad[0], bad[1], "j", "a", "r", "x", "s")
        except ValueError:
            continue
        raise AssertionError("bad value accepted: %s" % (bad,))
    print("s3 evidence selftest OK")


def main(argv):
    if argv[:1] == ["--selftest"]:
        selftest()
        return 0
    a, i = {}, 0
    while i < len(argv):
        if argv[i].startswith("--") and i + 1 < len(argv):
            a[argv[i][2:]] = argv[i + 1]
            i += 2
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
