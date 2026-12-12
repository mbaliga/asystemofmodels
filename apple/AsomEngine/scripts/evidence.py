#!/usr/bin/env python3
"""Append one asom.evidence/1 line (step S2, workflow apple-engine) to evidence.jsonl. Standard library only.

  evidence.py --out evidence.jsonl --platform macos-arm64 --level E4 --job macos-host --artifact NAME
              [--runner macos-26] [--arch arm64] [--reason TEXT]
  evidence.py --selftest

Levels: E0 stub/unit, E1 unsigned build, E3 SIMULATOR run, E4 VIRTUALIZED host run, BLOCKED (with --reason,
e.g. "S2-W1 arm64_32: ..." or "watchOS simulator runtime missing"). E4 is a hosted-VM result, NOT device evidence;
simulator results are SIMULATOR evidence; no row here closes a device item (all device rows stay NDV, OD-2).
Platform keys follow tools/evidence/matrix.py (macos-arm64, macos-x86_64). NOTE: matrix.py at this base rejects
level BLOCKED and platform `apple`; the integrator must filter those lines or extend matrix.py.
`reason` is an optional extra key after the schema's fixed keys.
"""
import json
import os
import platform
import sys

LEVELS = {"E0", "E1", "E3", "E4", "BLOCKED"}
PLATFORMS = {"ios", "ipados", "watchos", "macos-arm64", "macos-x86_64", "apple"}
KEYS = ["schema", "platform", "step", "level", "sha", "workflow", "job", "runner", "arch", "artifact"]


def build_line(platform_name, level, job, artifact, runner, arch, sha, reason=None):
    if platform_name not in PLATFORMS:
        raise ValueError("platform must be one of %s" % sorted(PLATFORMS))
    if level not in LEVELS:
        raise ValueError("level must be one of %s" % sorted(LEVELS))
    if level == "BLOCKED" and not reason:
        raise ValueError("a BLOCKED line needs --reason")
    doc = {
        "schema": "asom.evidence/1", "platform": platform_name, "step": "S2", "level": level, "sha": sha,
        "workflow": "apple-engine", "job": job, "runner": runner, "arch": arch, "artifact": artifact,
    }
    out = {k: doc[k] for k in KEYS}
    if reason:
        out["reason"] = reason
    return json.dumps(out, separators=(",", ":"))


def selftest():
    ok = True
    doc = json.loads(build_line("macos-arm64", "E4", "macos-host", "a", "macos-26", "arm64", "abc"))
    ok &= list(doc) == KEYS and doc["step"] == "S2" and doc["workflow"] == "apple-engine"
    doc = json.loads(build_line("watchos", "BLOCKED", "watch-spike", "a", "macos-26", "arm64", "abc", "S2-W1 arm64_32: x"))
    ok &= doc["reason"] == "S2-W1 arm64_32: x" and doc["level"] == "BLOCKED"
    for bad in (("tvos", "E3", None), ("macos", "E4", None), ("ios", "E9", None), ("watchos", "BLOCKED", None)):
        try:
            build_line(bad[0], bad[1], "j", "a", "r", "x", "s", bad[2])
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
            print(__doc__, file=sys.stderr)
            return 2
        opts[argv[i][2:]] = argv[i + 1]
        i += 2
    for k in ("out", "platform", "level", "job", "artifact"):
        if k not in opts:
            print("missing --%s" % k, file=sys.stderr)
            return 2
    arch = opts.get("arch") or {"x86_64": "x86_64", "arm64": "arm64", "aarch64": "arm64"}.get(platform.machine(), platform.machine())
    runner = opts.get("runner") or os.environ.get("RUNNER_LABEL", "unknown")
    try:
        line = build_line(opts["platform"], opts["level"], opts["job"], opts["artifact"], runner, arch,
                          os.environ.get("GITHUB_SHA", "unknown"), opts.get("reason"))
    except ValueError as e:
        print(str(e), file=sys.stderr)
        return 2
    with open(opts["out"], "a", encoding="utf-8") as f:
        f.write(line + "\n")
    print(line)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
