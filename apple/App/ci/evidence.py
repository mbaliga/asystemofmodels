#!/usr/bin/env python3
"""Append one asom.evidence/1 line to evidence.jsonl. Python 3 standard library only.

  evidence.py --out evidence.jsonl --platform ios --level E3 --job ios --artifact NAME [--runner macos-26] [--arch arm64]
  evidence.py --selftest

sha, workflow and (when not given) runner/arch come from the environment (GITHUB_SHA, GITHUB_WORKFLOW is not
used: the workflow name is fixed to apple-app). Levels: E0 unit/guard, E1 unsigned build, E3 simulator run.
"""
import json
import os
import platform
import sys

LEVELS = {"E0", "E1", "E2", "E3"}
PLATFORMS = {"ios", "ipados", "watchos", "apple"}
KEYS = ["schema", "platform", "step", "level", "sha", "workflow", "job", "runner", "arch", "artifact"]


def build_line(platform_name, level, job, artifact, runner, arch, sha):
    if platform_name not in PLATFORMS:
        raise ValueError("platform must be one of %s" % sorted(PLATFORMS))
    if level not in LEVELS:
        raise ValueError("level must be one of %s" % sorted(LEVELS))
    doc = {
        "schema": "asom.evidence/1",
        "platform": platform_name,
        "step": "S1",
        "level": level,
        "sha": sha,
        "workflow": "apple-app",
        "job": job,
        "runner": runner,
        "arch": arch,
        "artifact": artifact,
    }
    return json.dumps({k: doc[k] for k in KEYS}, separators=(",", ":"))


def selftest():
    line = build_line("ios", "E3", "ios", "a", "macos-26", "arm64", "abc")
    doc = json.loads(line)
    ok = list(doc) == KEYS and doc["step"] == "S1" and doc["workflow"] == "apple-app"
    for bad in (("tvos", "E3"), ("ios", "E9")):
        try:
            build_line(bad[0], bad[1], "j", "a", "r", "x", "s")
            ok = False
        except ValueError:
            pass
    print("selftest ok" if ok else "SELFTEST FAIL")
    return 0 if ok else 1


def main(argv):
    if argv == ["--selftest"]:
        return selftest()
    opts = {}
    i = 0
    while i < len(argv):
        if not argv[i].startswith("--") or i + 1 >= len(argv):
            print(__doc__)
            return 2
        opts[argv[i][2:]] = argv[i + 1]
        i += 2
    for need in ("out", "platform", "level", "job", "artifact"):
        if need not in opts:
            print("missing --" + need)
            return 2
    line = build_line(
        opts["platform"], opts["level"], opts["job"], opts["artifact"],
        opts.get("runner", os.environ.get("RUNNER_LABEL", "unknown")),
        opts.get("arch", platform.machine()),
        os.environ.get("GITHUB_SHA", "unknown"),
    )
    with open(opts["out"], "a", encoding="utf-8") as fh:
        fh.write(line + "\n")
    print(line)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
