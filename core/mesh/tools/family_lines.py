#!/usr/bin/env python3
"""Print per-family result lines from the Gradle test XML of :core:contract, :core:manifest and :core:mesh. Python 3 standard library only.

  family_lines.py [--root REPO_ROOT] [--require-all]

It prints the lab families' own `family <F>: n vectors, p pass, f fail` lines (from MeshFamiliesTest), then one line per S3 check group:
tests, failures, skipped. Exit 1 when any group has a failure, or (with --require-all) when a group has no tests at all.
"""
import glob
import os
import re
import sys

GROUPS = [
    ("EgressMemberSetTest", r"contract\.EgressMemberSetTest"),
    ("RouteRecord goldens (default Json + desktop-sink Json), W00/W01/W01b in place", r"contract\.S3ContractTest"),
    ("M10 prior/source/approvals", r"manifest\.M10PriorSourceTest"),
    ("NikSigner round trip", r"manifest\.NikSignerRoundTripTest"),
    ("W09 + W10 (fingerprint, destination eligibility)", r"mesh\.net\.NetVectorsTest"),
    ("W08 live handshake (both roles)", r"mesh\.tls\.W08HandshakeTest|mesh\.session\.HostileFramesTest|mesh\.integration\.HostileFramesTlsTest"),
    ("L-L13..L-L19 and the real-TLS integration gate", r"mesh\.integration\.ProtoIntegrationGateTest|mesh\.ledger\.LedgerLawsPropertyTest|mesh\.session\.SessionLawsTest"),
    ("fail-closed FC-1..FC-5 (a sink throw stops all frames)", r"mesh\.ledger\.FailClosedTest|mesh\.session\.FailClosedTest"),
    ("W08 live against the node facade, both roles (W08ServerMain)", r"mesh\.testkit\.W08ServerMainTest"),
    ("quiescence (real node, timers running, 0 dials and 0 frames over 60 simulated s without a reason)", r"mesh\.node\.QuiescenceTest"),
    ("MeshNode facade (pairing with typed SAS, executor, endpoints, manifest approval)", r"mesh\.node\.NodeFacadeTest"),
    ("TestLenderMain as real processes", r"mesh\.testkit\.TestLenderMainTest"),
    ("lender admission S3_PLAN 4.2", r"mesh\.policy\.LenderAdmissionTest"),
    ("leaf never written to disk, FileNikStore permissions/symlinks/passphrase", r"mesh\.identity\.IdentityTest"),
    ("FileRegistryStore + registry", r"mesh\.trust\.FileRegistryStoreTest|mesh\.trust\.PeerRegistry"),
    ("listener/dialer eligibility on real sockets", r"mesh\.transport\.ListenerDialerTest"),
    ("source laws (no android.*, no locate code, no telemetry dependency)", r"mesh\.SourceLawTest"),
    ("lab families through the promoted modules", r"mesh\.conformance\.MeshFamiliesTest"),
]


def main(argv):
    root = "."
    require_all = "--require-all" in argv
    if "--root" in argv:
        root = argv[argv.index("--root") + 1]
    suites = []
    for mod in ("core/contract", "core/manifest", "core/mesh"):
        for x in glob.glob(os.path.join(root, mod, "build/test-results/test/*.xml")):
            text = open(x, encoding="utf-8").read()
            head = text[:4000]
            name = re.search(r'testsuite name="([^"]+)"', head).group(1)
            m = re.search(r'tests="(\d+)" skipped="(\d+)" failures="(\d+)" errors="(\d+)"', head)
            suites.append((name, int(m.group(1)), int(m.group(2)), int(m.group(3)) + int(m.group(4)), text))
    for name, _, _, _, text in suites:
        if name.endswith("MeshFamiliesTest"):
            seen = set()
            for line in text.splitlines():
                if line.startswith("family ") and line not in seen:
                    seen.add(line)
                    print(line)
    bad = False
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
