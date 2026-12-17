#!/usr/bin/env python3
"""Three real asom-node processes on one machine, driven through their own consoles (`--interactive`), for the Windows and macOS legs of mesh-e2e.yml. Standard library only.

    console_e2e.py --lib <testkit lib> --main <launcher class> --work <dir> --out <dir> [--java java] [--requests 200] [--ports 11436,11437,11438] [--jvm-opt X] [--runas "<prefix>"]

Why a console and not asom-loadgen: on Windows and macOS the node serves no control socket in S3 (docs/s3/DESKTOP.md "Not built"), so the loadgen's transport does not exist there
(BLOCKED(node-defect), see docs/s3/FLEET.md). The nodes' own consoles are the one place their verbs run; this script drives them exactly as desktop/packaging/ci/mesh_two_process.py does,
and borrows its Node/pair helpers. The load is `chat` requests through one borrower; the evidence is the nodes' own ledgers, joined and checked by tools/mesh/join_ledgers.py.

What this is NOT: a test of the real network interface (the test launchers use the loopback adapter and answer the Windows listener gate Open), of the Windows firewall gate, or of
llama.cpp (the lenders' engine is scripted). It is the three-process mesh with real TLS, real ledgers and a kill and a restart, on that OS. VIRTUALIZED - NOT DEVICE EVIDENCE.
"""
import argparse
import glob
import json
import os
import re
import shutil
import sys
import time

# The lender's contention governor serves only after "other" CPU has stayed below eligiblePermille (default 20%) and holds a 10-minute hold-down after a
# contention signal. A hosted runner running two JVMs, Gradle and the build never settles, so the lender stays ARMED (CI 2026-12-12, Windows and Linux). These
# drivers are CI-only: the contention gates are made non-binding; power, thermal, the FSM and the host gate stay real. Real installs use their own config.
GOVERNOR_TEST_GATES = {"cpuOtherDrainPermille": 1000, "gpuOtherDrainPermille": 1000, "eligiblePermille": 1000}

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "..", "desktop", "packaging", "ci"))
sys.path.insert(0, HERE)
import mesh_two_process as m  # noqa: E402  (Node, pair, Fail, Evidence: the scenario helpers the two-process job already runs on every OS)
import join_ledgers as jl  # noqa: E402


def tags_by_name(node):
    text = node.ok("peers")
    return {mt.group(1): mt.group(2) for mt in re.finditer(r"peer - (\S+) \(self-reported\)\s+tag=(\S+)", text)}


def find_one(home, pattern):
    hits = sorted(glob.glob(os.path.join(home, "**", pattern), recursive=True))
    return hits[0] if hits else None


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--lib", required=True)
    ap.add_argument("--main", default="xyz.mdhv.asom.desktop.testkit.NodeTestLauncher")
    ap.add_argument("--java", default="java")
    ap.add_argument("--work", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--requests", type=int, default=200)
    ap.add_argument("--ports", default="11436,11437,11438")
    ap.add_argument("--jvm-opt", action="append", default=[])
    ap.add_argument("--runas", default="")
    ap.add_argument("--evidence", default=None)
    a = ap.parse_args()
    ev = m.Evidence(a.evidence)
    os.makedirs(a.work, exist_ok=True)
    os.makedirs(a.out, exist_ok=True)
    ports = [int(p) for p in a.ports.split(",")]
    spec = [("borrower", ["--local-busy"]), ("lender1", ["--lender"]), ("lender2", ["--lender"])]
    nodes, homes = [], {}
    for (name, flags), port in zip(spec, ports):
        h = os.path.join(a.work, name)
        os.makedirs(h, exist_ok=True)
        if os.name == "posix":
            os.chmod(h, 0o777)
        with open(os.path.join(h, "node.json"), "w") as f:
            json.dump({"meshPort": port, "eligibleHoldMs": 0, "sampleIntervalMs": 100, **GOVERNOR_TEST_GATES}, f)
        homes[name] = h
        nodes.append(m.Node(a, name, h, flags))
    B, L1, L2 = nodes
    fails = 0
    try:
        for n in nodes:
            n.start()
        ev.step("start", detail=f"three processes, mesh ports {ports}, launcher {a.main.rsplit('.', 1)[-1]}")
        for n in nodes:
            n.yes("mesh enable", r"Enable the mesh")
            n.yes("lan confirm ifindex:1", r"Confirm ifindex:1")
        for lender in (L1, L2):
            da, db = m.pair(lender, B, lambda s: [s.replace(" ", "")])
            if da != 0 or db != 0:
                raise m.Fail(f"pairing {lender.name} with the borrower failed (exits {da}, {db})")
        bt, t1, t2 = tags_by_name(B), tags_by_name(L1), tags_by_name(L2)
        tag_b = next(iter(t1.values()))
        for lender, tg in ((L1, t1), (L2, t2)):
            lender.yes(f"peers grant {next(iter(tg.values()))} --scopes infer,state", r"Grant ")
        for name, tg in bt.items():
            B.yes(f"peers grant {tg} --route on", r"Grant ")
        for lender in (L1, L2):
            lender.yes("lend on", r"Lend this machine")
        for lender in (L1, L2):
            end = time.time() + 60
            while "SERVING" not in lender.ok("mesh status"):
                if time.time() > end:
                    # say which input blocks it: `mesh status` prints the local-only 'waiting for' line, `doctor` the presence and GPU lines
                    raise m.Fail(f"{lender.name} never reached SERVING" + m.diagnostics(lender))
                time.sleep(0.5)
        B.ok("mesh trace on")
        ev.step("paired-and-lending", detail="borrower paired with two lenders, both SERVING")

        served = {"peer": 0, "local": 0, "failed": 0}
        kill_at, back_at = a.requests * 2 // 5, a.requests * 7 // 10
        for i in range(a.requests):
            if i == kill_at:
                L1.kill()
                ev.step("kill", detail=f"lender1 killed before request {i}")
            if i == back_at:
                L1.close()
                nodes[1] = L1 = m.Node(a, "lender1", homes["lender1"], ["--lender"])
                L1.start()
                L1.yes("lend on", r"Lend this machine")
                ev.step("restart", detail=f"lender1 restarted and lending before request {i}")
            out = B.ok(f'chat stories15m "request {i}"', 120)
            served["peer" if "tok0" in out else "local" if "loc0" in out else "failed"] += 1
        ev.step("requests", ok=served["failed"] == 0 and served["peer"] > 0, detail=f"{a.requests} chat requests: {served}")
        fails += served["failed"] > 0 or served["peer"] == 0
        time.sleep(4)
        B.ok("mesh trace off")
        for n in nodes:
            n.close()
        # the nodes' own ledgers, as files on this machine (the export verb needs a daemon-side path on these hosts, the files are the same rows)
        for name, h in homes.items():
            d = os.path.join(a.out, "nodes", name)
            os.makedirs(d, exist_ok=True)
            led = find_one(h, "ledger.jsonl")
            tr = find_one(h, "mesh-trace.jsonl")
            if not led:
                raise m.Fail(f"{name}: no ledger.jsonl under {h}")
            shutil.copy2(led, os.path.join(d, "ledger.jsonl"))
            if tr:
                shutil.copy2(tr, os.path.join(d, "trace.jsonl"))
        # a node's own tag is what its peers call it: the borrower's is what lender1 sees, a lender's is what the borrower sees
        own = {"borrower": tag_b, "lender1": bt.get("lender1"), "lender2": bt.get("lender2")}
        for name, tg in own.items():
            with open(os.path.join(a.out, "nodes", name, "identity.json"), "w") as f:
                json.dump({"name": name, "tag": tg}, f)
        loaded = jl.load_run(a.out)
        res = jl.check(loaded)
        for law, v in res["laws"].items():
            real = [x for x in v["violations"] if not x.startswith("non-vacuity")]
            vacuous = [x for x in v["violations"] if x.startswith("non-vacuity")]
            ok = not real and v["cases"] > 0
            ev.step(f"law-{law}", ok=ok, detail=f"cases={v['cases']} violations={len(real)}" + (f"; NOTE non-vacuity: {len(vacuous)} frame types not seen on a session closed by both nodes" if vacuous else ""))
            fails += not ok
        j = res["joins"]["attempts"]
        ev.step("attempt-join", ok=j["attemptsJoined"] > 0 and j["orphansInClosedSessions"] == 0, detail=f"joined={j['attemptsJoined']} orphans(requester/lender)={j['requesterOrphans']}/{j['lenderOrphans']} on closed sessions={j['orphansInClosedSessions']}")
        fails += not (j["attemptsJoined"] > 0 and j["orphansInClosedSessions"] == 0)
        with open(os.path.join(a.out, "console-e2e.json"), "w") as f:
            json.dump({"label": "VIRTUALIZED - NOT DEVICE EVIDENCE", "served": served, "ports": ports, "laws": {k: {"cases": v["cases"], "violationCount": v["violationCount"]} for k, v in res["laws"].items()}, "joins": j}, f, indent=1)
        ev.step("done", ok=not fails, detail="three-node console scenario " + ("passed" if not fails else "FAILED") + " (VIRTUALIZED)")
        return 1 if fails else 0
    except m.Fail as e:
        ev.step("failed", ok=False, detail=str(e))
        for n in nodes:
            try:
                print(f"--- {n.name} stderr tail ---\n" + open(n.errlog, "rb").read()[-1200:].decode("utf-8", "replace"), file=sys.stderr)
            except OSError:
                pass
        return 1
    finally:
        for n in nodes:
            try:
                n.close()
            except Exception:
                pass


if __name__ == "__main__":
    sys.exit(main())
