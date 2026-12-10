#!/usr/bin/env python3
"""Append one asom.evidence/1 line for the apple-mesh-app workflow to a file. Python 3 standard library only.

  evidence_mesh.py --out evidence.jsonl --platform ios --level E3 --job e2e-iphone --artifact NAME [--status pass|BLOCKED(reason)] [--runner macos-26] [--arch arm64] [--label TEXT]
  evidence_mesh.py --selftest

Levels: E0 unit or guard, E1 unsigned build, E3 simulator run, and for the Linux dry run of the bridge `E0-lab` is NOT a level: it is written as E0 with the label that says what ran.
The step is S3 and the workflow is apple-mesh-app. `status` is `pass` or `BLOCKED(<reason>)`; a line is written only for something that ran or was blocked, never for something skipped.
"""
import json
import os
import platform
import re
import sys

LEVELS = {"E0", "E1", "E2", "E3"}
PLATFORMS = {"ios", "ipados", "apple", "linux"}
KEYS = ["schema", "platform", "step", "level", "sha", "workflow", "job", "runner", "arch", "artifact", "status", "label"]
STATUS = re.compile(r"^(pass|BLOCKED\([^()]{1,120}\))$")


def build_line(platform_name, level, job, artifact, runner, arch, sha, status="pass", label=""):
    if platform_name not in PLATFORMS:
        raise ValueError("platform must be one of %s" % sorted(PLATFORMS))
    if level not in LEVELS:
        raise ValueError("level must be one of %s" % sorted(LEVELS))
    if not STATUS.match(status):
        raise ValueError("status must be pass or BLOCKED(<reason>)")
    doc = {"schema": "asom.evidence/1", "platform": platform_name, "step": "S3", "level": level, "sha": sha, "workflow": "apple-mesh-app", "job": job,
           "runner": runner, "arch": arch, "artifact": artifact, "status": status, "label": label}
    return json.dumps({k: doc[k] for k in KEYS}, separators=(",", ":"))


def selftest():
    ok = True
    line = build_line("ios", "E3", "e2e-iphone", "a", "macos-26", "arm64", "abc", "pass", "SIMULATOR")
    doc = json.loads(line)
    ok &= list(doc) == KEYS and doc["step"] == "S3" and doc["workflow"] == "apple-mesh-app"
    ok &= json.loads(build_line("ipados", "E3", "j", "a", "r", "x", "s", "BLOCKED(runner network)"))["status"] == "BLOCKED(runner network)"
    for bad in (("tvos", "E3", "pass"), ("ios", "E9", "pass"), ("ios", "E3", "maybe"), ("ios", "E3", "BLOCKED()"), ("ios", "E3", "blocked(x)")):
        try:
            build_line(bad[0], bad[1], "j", "a", "r", "x", "s", bad[2])
            ok = False
        except ValueError:
            pass
    print("selftest ok" if ok else "SELFTEST FAIL")
    return 0 if ok else 1


def main(argv):
    if "--selftest" in argv:
        return selftest()
    opts = {}
    it = iter(argv)
    for a in it:
        if a.startswith("--"):
            opts[a[2:]] = next(it, "")
    for need in ("out", "platform", "level", "job", "artifact"):
        if need not in opts:
            print("missing --%s" % need, file=sys.stderr)
            return 2
    sha = os.environ.get("GITHUB_SHA", "")
    runner = opts.get("runner") or os.environ.get("RUNNER_LABEL", "") or platform.system()
    arch = opts.get("arch") or platform.machine()
    try:
        line = build_line(opts["platform"], opts["level"], opts["job"], opts["artifact"], runner, arch, sha, opts.get("status", "pass"), opts.get("label", ""))
    except ValueError as e:
        print(str(e), file=sys.stderr)
        return 2
    with open(opts["out"], "a", encoding="utf-8") as f:
        f.write(line + "\n")
    print(line)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
