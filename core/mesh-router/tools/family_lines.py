#!/usr/bin/env python3
"""Print per-family and per-check result lines from the Gradle test XML of :core:mesh-router and :server. Python 3 standard library only.

  family_lines.py [--root REPO_ROOT] [--require-all]

It prints (from the tests' own standard output) the lines `family <F>: n vectors, p pass, f fail` of R01 to R06, M08 and R10 to R15, the property-test lines
`<name> seeds: a..b cases: n violations: v`, the 3-node real-TLS lines, the replay line and the SIMULATED lines (labelled as such), then one line per check
group (tests, failures, skipped). Exit 1 when any group has a failure, or (with --require-all) when a group has no tests, or when a family has fewer vectors
than its floor or any failing vector.
"""
import glob
import os
import re
import sys

GROUPS = [
    ("R01-R06 + M08 in place (lab vectors through the promoted router)", r"meshrouter\.conformance\.RouterFamiliesTest"),
    ("R10-R15 vectors (reservations, kick, advice bounds, cloud spill, scheduler, tie-break)", r"meshrouter\.S3FamiliesTest"),
    ("seeded property tests (10 000 cases each): determinism, peer-order independence, AdviceBounds rules 1-6, tie-break reach, reservations", r"meshrouter\.S3PropertyTest"),
    ("MeshPipeline over fakes: ledger choreography, FC-1, failover, interruption, D42(b), kicks, spread, advice, trace and replay", r"meshrouter\.PipelineTest"),
    ("advisor on a distinct engine, grammar, bands, trigger", r"meshrouter\.AdvisorTest"),
    ("in-JVM 3-node real-TLS: burst, two requesters, interruption, failover, kick/probe, revoke, joins, cloud, keyless, advisor", r"meshrouter\.ThreeNodeTlsTest"),
    ("S3 units: reservations into E3, SELF queue, tie key, scheduler, priors, alias, kick back-off, trace content", r"meshrouter\.S3UnitTest"),
    ("SIMULATED EEF vs round-robin p95", r"meshrouter\.EefSimulationTest"),
    ("lab router laws RL1-RL20 and M08 unit tests (promoted)", r"meshrouter\.(RouterLawsTest|ReviewFixTest|ClaimTrackerTest|TrackerFixTest|ArithmeticTest|LiveStateFixTest|OracleFiltersTest|WorkedExampleTest|R04ThroughMeshTest|TrackerDiscRangeTest)"),
    ("server with a MeshRuntime (headers, rows, in-band interruption, LEDGER_UNAVAILABLE, asom-peer models, S2 byte-identity)", r"server\.MeshServerTest"),
]
LINE = re.compile(r"^(family R\d\d:|family M08:|.* seeds: \d+\.\.\d+ cases: |3-node TLS|two requesters|kick then probe|interruption:|advisor,|replay equality|SIMULATED|  gap \d+ ms|  EEF p95|burst spread|router families R01|RL\d+ |  law R)")
FLOORS = {"R10": 30, "R11": 20, "R12": 45, "R13": 20, "R14": 15, "R15": 20}


def main(argv):
    root = "."
    require_all = "--require-all" in argv
    if "--root" in argv:
        root = argv[argv.index("--root") + 1]
    suites = []
    for mod in ("core/mesh-router", "server"):
        for x in glob.glob(os.path.join(root, mod, "build/test-results/test/*.xml")):
            text = open(x, encoding="utf-8").read()
            head = text[:4000]
            name = re.search(r'testsuite name="([^"]+)"', head).group(1)
            m = re.search(r'tests="(\d+)" skipped="(\d+)" failures="(\d+)" errors="(\d+)"', head)
            suites.append((name, int(m.group(1)), int(m.group(2)), int(m.group(3)) + int(m.group(4)), text))
    bad = False
    seen = set()
    fam = {}
    for name, _, _, _, text in suites:
        if not (name.endswith("S3FamiliesTest") or name.endswith("RouterFamiliesTest") or name.endswith("S3PropertyTest") or name.endswith("ThreeNodeTlsTest")
                or name.endswith("PipelineTest") or name.endswith("EefSimulationTest") or name.endswith("RouterLawsTest") or name.endswith("R04ThroughMeshTest")):
            continue
        for line in text.splitlines():
            line = re.sub(r"^\s*<system-out><!\[CDATA\[", "", line)
            if LINE.search(line) and line not in seen:
                seen.add(line)
                print(line)
                m = re.match(r"family (\w+): (\d+) vectors, (\d+) pass, (\d+) fail", line)
                if m:
                    fam[m.group(1)] = (int(m.group(2)), int(m.group(3)), int(m.group(4)))
    for f, floor in FLOORS.items():
        n, p, fl = fam.get(f, (0, 0, 0))
        ok = n >= floor and p == n and fl == 0
        print("%s: family %s has %d vectors (floor %d), %d pass, %d fail" % ("PASS" if ok else "FAIL", f, n, floor, p, fl))
        bad = bad or not ok
    for f in ("R01", "R02", "R03", "R04", "R05", "R06", "M08"):
        n, p, fl = fam.get(f, (0, 0, 0))
        ok = n > 0 and p == n and fl == 0
        print("%s: family %s has %d vectors, %d pass, %d fail" % ("PASS" if ok else "FAIL", f, n, p, fl))
        bad = bad or not ok
    for label, pat in GROUPS:
        sel = [s for s in suites if re.search(pat, s[0])]
        tests = sum(s[1] for s in sel)
        skipped = sum(s[2] for s in sel)
        fails = sum(s[3] for s in sel)
        status = "PASS" if tests > 0 and fails == 0 else ("EMPTY" if tests == 0 else "FAIL")
        if fails or (require_all and tests == 0):
            bad = True
        print("%s: %s: %d tests, %d failures, %d skipped" % (status, label, tests, fails, skipped))
    print("total: %d tests, %d failures" % (sum(s[1] for s in suites), sum(s[3] for s in suites)))
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
