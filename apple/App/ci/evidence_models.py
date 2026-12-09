#!/usr/bin/env python3
"""Append one asom.evidence/1 line (step S2, workflow apple-models) to evidence.jsonl. Python 3 standard library only.

  evidence_models.py --out evidence.jsonl --platform ios --level E3 --job ios-e2e --artifact NAME [--runner macos-26]
                     [--arch arm64] [--reason TEXT]
  evidence_models.py --selftest

Levels: E0 logic/guard (no Apple toolchain), E1 unsigned build, E3 SIMULATOR run, BLOCKED (needs --reason, e.g.
"BLOCKED(watchOS simulator runtime missing)" or "BLOCKED(S2-W1)": the two are distinct and never conflated).
No row here is device evidence: every Apple device row stays NEEDS-DEVICE-VALIDATION (OD-2).
`reason` is an optional extra key after the schema's fixed keys.
"""
import json
import os
import platform
import sys

LEVELS = {"E0", "E1", "E3", "BLOCKED"}
PLATFORMS = {"ios", "ipados", "watchos", "macos-arm64", "apple", "linux-x86_64"}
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
        "workflow": "apple-models", "job": job, "runner": runner, "arch": arch, "artifact": artifact,
    }
    out = {k: doc[k] for k in KEYS}
    if reason:
        out["reason"] = reason
    return json.dumps(out, separators=(",", ":"))


def selftest():
    ok = True
    doc = json.loads(build_line("ios", "E3", "ios-e2e", "a", "macos-26", "arm64", "abc"))
    ok &= list(doc) == KEYS and doc["step"] == "S2" and doc["workflow"] == "apple-models"
    doc = json.loads(build_line("watchos", "BLOCKED", "watch-e2e", "a", "macos-26", "arm64", "abc", "BLOCKED(S2-W1)"))
    ok &= doc["reason"] == "BLOCKED(S2-W1)" and doc["level"] == "BLOCKED"
    for bad in (("tvos", "E3", None), ("ios", "E9", None), ("watchos", "BLOCKED", None), ("ios", "E4", None)):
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
    for need in ("out", "platform", "level", "job", "artifact"):
        if need not in opts:
            print("missing --" + need, file=sys.stderr)
            return 2
    try:
        line = build_line(
            opts["platform"], opts["level"], opts["job"], opts["artifact"],
            opts.get("runner", os.environ.get("RUNNER_LABEL", "unknown")),
            opts.get("arch", platform.machine()),
            os.environ.get("GITHUB_SHA", "unknown"), opts.get("reason"),
        )
    except ValueError as exc:
        print(str(exc), file=sys.stderr)
        return 2
    with open(opts["out"], "a", encoding="utf-8") as fh:
        fh.write(line + "\n")
    print(line)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
