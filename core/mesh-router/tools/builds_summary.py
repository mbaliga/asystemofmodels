#!/usr/bin/env python3
"""Count the tests of the separate Gradle builds (lab, desktop, ubuntu-touch/jvm, engine) from their test XML and name every failure. Python 3 standard library only.

  builds_summary.py [--root REPO_ROOT] [--allow-known]

Prints `<build>: tests=N failures=F skipped=S` for each build, and every failing test by class and name.

`--allow-known` accepts exactly the failures in KNOWN_RED and no others. KNOWN_RED lists tests that are red at the S3 base commit because an EARLIER package
(s3-mesh-core) added to the frozen v1 contract (Egress `peer`, header `X-Asom-Failover`, error code `LEDGER_UNAVAILABLE`) while the tests below, which live in
`lab/` or `ubuntu-touch/` (not owned by s3-mesh-router), still pin the v1 sets. They are the integrator's R2 items; this package neither edits them nor hides them:
the job names them, fails on any other red test, and fails when a listed one has turned green without the list being updated.
"""
import glob
import os
import re
import sys
import xml.etree.ElementTree as ET

BUILDS = {
    "lab": "lab/*/build/test-results/test/*.xml",
    "desktop": "desktop/*/build/test-results/test/*.xml",
    "ubuntu-touch/jvm": "ubuntu-touch/jvm/*/build/test-results/test/*.xml",
    "engine": "engine/*/build/test-results/test/*.xml",
}
# Empty since the integration of s3-mesh-core (2026-12-10): the seven tests that were red at the S3 base because they asserted the frozen v1 sets
# (peer egress, X-Asom-Failover, LEDGER_UNAVAILABLE) now assert the S3 additions, so any red test is unexpected.
KNOWN_RED: set = set()


def is_known(c, n):
    """A test name may be cut short by the report (the lab truncates a long vector description), so a prefix either way counts as the same test."""
    return any(kc == c and (kn == n or kn.startswith(n) or n.startswith(kn)) for kc, kn in KNOWN_RED)


def scan(root):
    out = {}
    for label, pat in BUILDS.items():
        t = f = s = 0
        failed = []
        for x in sorted(glob.glob(os.path.join(root, pat))):
            tree = ET.parse(x).getroot()
            for tc in tree.findall("testcase"):
                t += 1
                if tc.find("skipped") is not None:
                    s += 1
                if tc.find("failure") is not None or tc.find("error") is not None:
                    f += 1
                    failed.append((tc.get("classname"), tc.get("name")))
        out[label] = (t, f, s, failed)
    return out


def main(argv):
    root = argv[argv.index("--root") + 1] if "--root" in argv else "."
    allow_known = "--allow-known" in argv
    res = scan(root)
    bad = False
    all_failed = set()
    for label, (t, f, s, failed) in res.items():
        print(f"{label}: tests={t} failures={f} skipped={s}")
        if t == 0:
            print(f"  EMPTY: no test results found for {label}")
            bad = True
        for c, n in failed:
            all_failed.add((c, n))
            tag = "known-red (S3 base, not this package)" if is_known(c, n) else "UNEXPECTED"
            print(f"  red: {c} {n}: {tag}")
    if allow_known:
        unexpected = [x for x in all_failed if not is_known(*x)]
        gone = [x for x in KNOWN_RED if not any(is_known(*x) and x[0] == c and (x[1] == n or x[1].startswith(n) or n.startswith(x[1])) for c, n in all_failed)]
        for c, n in gone:
            print(f"  green now (update KNOWN_RED): {c} {n}")
        bad = bad or bool(unexpected) or bool(gone)
    else:
        bad = bad or bool(all_failed)
    total = sum(v[0] for v in res.values())
    print(f"total across the four builds: {total} tests, {sum(v[1] for v in res.values())} failures")
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
