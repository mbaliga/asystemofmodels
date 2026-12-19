#!/usr/bin/env python3
"""Self-test (standard library, `python3 -I tools/mesh/test_governor_gates.py`): every CI launcher that starts a LENDER on a shared hosted runner must make the contention governor's
gates non-binding, and the config it writes must be one NodeConfig.parse accepts (closed schema, eligiblePermille <= each drain threshold).

Why: on a hosted runner "other CPU" is the whole machine, so a lender with the default gates (drain 400 permille for 10 s, then a 10-minute hold-down) leaves SERVING seconds into the load
and never serves again (CI 2026-12-12: Windows "lender1 never reached SERVING", Linux fleet GOAWAY:shutdown on B, C, D at load +26 s). This test fails for a node.json without the gates."""
import json
import os
import re
import sys

ROOT = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", ".."))
GATES = ("cpuOtherDrainPermille", "gpuOtherDrainPermille", "eligiblePermille")


def read(rel):
    with open(os.path.join(ROOT, rel), encoding="utf-8") as f:
        return f.read()


def schema_keys():
    kt = read("desktop/node-core/src/main/kotlin/xyz/mdhv/asom/desktop/NodeConfig.kt")
    block = re.search(r"private val KEYS = setOf\((.*?)\)", kt, re.S).group(1)
    return set(re.findall(r'"(\w+)"', block))


def check(name, cfg, keys, fails):
    unknown = set(cfg) - keys
    if unknown:
        fails.append(f"{name}: unknown NodeConfig key(s) {sorted(unknown)}")
    for g in GATES:
        if cfg.get(g) != 1000:
            fails.append(f"{name}: {g} is {cfg.get(g)!r}, must be 1000 (non-binding) on a shared hosted runner")
    if cfg.get("eligiblePermille", 200) > min(cfg.get("cpuOtherDrainPermille", 400), cfg.get("gpuOtherDrainPermille", 400)):
        fails.append(f"{name}: eligiblePermille exceeds a drain threshold (NodeConfig.parse refuses it)")


def main():
    keys, fails = schema_keys(), []
    m = re.search(r"printf '(\{.*?\})\\n' > \"\$HOME/node.json\"", read("tools/mesh/fleet/run-node.sh"))
    if not m:
        fails.append("run-node.sh: no default node.json printf found")
    else:
        check("tools/mesh/fleet/run-node.sh", json.loads(m.group(1)), keys, fails)
    for rel in ("tools/mesh/console_e2e.py", "desktop/packaging/ci/mesh_two_process.py"):
        g = re.search(r"GOVERNOR_TEST_GATES = (\{.*?\})", read(rel))
        if not g:
            fails.append(f"{rel}: GOVERNOR_TEST_GATES missing")
        else:
            check(rel, eval(g.group(1), {"__builtins__": {}}), keys, fails)  # a literal dict of str: int, written in the file just read
    for f in fails:
        print("FAIL", f)
    print("governor-gates selftest:", "FAILED" if fails else "ok")
    return 1 if fails else 0


if __name__ == "__main__":
    sys.exit(main())
