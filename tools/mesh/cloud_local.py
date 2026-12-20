#!/usr/bin/env python3
"""A REDUCED LOCAL cloud-member scenario: two real asom-node processes (A keyed, B lending) plus the TEST ONLY mock provider, on one machine. Standard library only.

    cloud_local.py --lib <node-core build/testkit/lib> --work <dir> --out <dir> [--java java] [--main xyz.mdhv.asom.desktop.testkit.NodeTestLauncher]

It is NOT the five-node Docker fleet (that needs Docker and the packaged .deb; see docs/s3/FLEET.md). It drives the nodes through their own consoles (`--interactive`) like
console_e2e.py, and runs the SAME fleet_assert.py functions the fleet runs for the cloud checks over what it collected:
  1. a mock provider (tools/mesh/fleet/mock_provider.py) on 127.0.0.1, logging request headers;
  2. node A started with ASOM_TESTKIT=1 and ASOM_TEST_PROVIDER_URLS=openrouter=http://127.0.0.1:<port>/v1 (TEST ONLY; B has neither), a dummy key typed into A's console;
  3. A and B paired, B lending stories15m; then on A: two requests for llama-3.3-70b (cloud: the mock answers with A's key), one for stories15m (peer: B answers); on B: the cloud request (refused);
  4. fleet_assert.cloud_served_checks, override_banner_checks and key_leak_mock_log_check, plus a grep of every file of both homes for the dummy key (the mock's own log excluded).
VIRTUALIZED - NOT DEVICE EVIDENCE: loopback interfaces, the scripted lender engine, no Docker, no packaged install, no real provider.
"""
import argparse
import json
import os
import re
import shutil
import socket
import subprocess
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "..", "desktop", "packaging", "ci"))
sys.path.insert(0, HERE)
import mesh_two_process as m  # noqa: E402
import fleet_assert as fa  # noqa: E402

GOV = {"cpuOtherDrainPermille": 1000, "gpuOtherDrainPermille": 1000, "eligiblePermille": 1000}


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def tags(node):
    return {mt.group(1): mt.group(2) for mt in re.finditer(r"peer - (\S+) \(self-reported\)\s+tag=(\S+)", node.ok("peers"))}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--lib", required=True)
    ap.add_argument("--main", default="xyz.mdhv.asom.desktop.testkit.NodeTestLauncher")
    ap.add_argument("--java", default="java")
    ap.add_argument("--work", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--runas", default="", help='a command prefix to run the nodes as a normal user when this runs as root, e.g. "setpriv --reuid=65534 --regid=65534 --clear-groups" (the node refuses root)')
    a = ap.parse_args()
    a.jvm_opt = []
    os.makedirs(a.work, exist_ok=True)
    os.makedirs(os.path.join(a.out, "mock-provider"), exist_ok=True)
    key = "sk-local-DUMMY-" + "".join(chr(97 + b % 26) for b in os.urandom(14)) + "-" + str(int(time.time()))
    vault_pass = "local vault passphrase " + str(int.from_bytes(os.urandom(3), "big"))
    mport = free_port()
    mock_log = os.path.join(a.out, "mock-provider", "headers.jsonl")
    mock = subprocess.Popen([sys.executable, "-I", os.path.join(HERE, "fleet", "mock_provider.py"), "--port", str(mport), "--host", "127.0.0.1", "--log", mock_log], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    end = time.time() + 15
    while time.time() < end:
        try:
            socket.create_connection(("127.0.0.1", mport), 1).close()
            break
        except OSError:
            time.sleep(0.1)
    homes = {}
    nodes = {}
    results = []

    def step(name, ok, detail):
        results.append(ok)
        print(("PASS " if ok else "FAIL ") + name + ": " + detail, flush=True)

    try:
        for name, flags in (("A", []), ("B", ["--lender"])):
            h = os.path.join(a.work, name)
            os.makedirs(h, exist_ok=True)
            if os.name == "posix" and a.runas:
                os.chmod(h, 0o777)
            with open(os.path.join(h, "node.json"), "w") as f:
                json.dump({"meshPort": free_port(), "eligibleHoldMs": 0, "sampleIntervalMs": 100, **GOV}, f)
            homes[name] = h
            nodes[name] = m.Node(a, name, h, flags)
        # TEST ONLY: only A is started with the testkit variable and the override
        os.environ["ASOM_TESTKIT"] = "1"
        os.environ["ASOM_TEST_PROVIDER_URLS"] = f"openrouter=http://127.0.0.1:{mport}/v1"
        nodes["A"].start()
        del os.environ["ASOM_TEST_PROVIDER_URLS"]
        nodes["B"].start()
        A, B = nodes["A"], nodes["B"]
        for n in (A, B):
            n.yes("mesh enable", r"Enable the mesh")
            n.yes("lan confirm ifindex:1", r"Confirm ifindex:1")
        da, db = m.pair(B, A, lambda s: [s.replace(" ", "")])
        if da != 0 or db != 0:
            raise m.Fail(f"pairing failed (exits {da}, {db})")
        tb, ta = tags(A), tags(B)  # tb: what A calls B; ta: what B calls A
        B.yes(f"peers grant {next(iter(ta.values()))} --scopes infer,state", r"Grant ")
        A.yes(f"peers grant {next(iter(tb.values()))} --route on", r"Grant ")
        B.yes("lend on", r"Lend this machine")
        t_end = time.time() + 60
        while "SERVING" not in B.ok("mesh status"):
            if time.time() > t_end:
                raise m.Fail("B never reached SERVING" + m.diagnostics(B))
            time.sleep(0.5)
        # the dummy key, typed into A's console (a secret prompt: never echoed)
        A.send("keys add openrouter")
        while True:
            mt, _ = A.expect(r"(New vault passphrase: |Repeat the passphrase: |Key for openrouter: |Vault passphrase: )", 60)
            is_key = mt.group(1).startswith("Key for")
            A.send(key if is_key else vault_pass)
            if is_key:
                break
        A.expect(r"exit=(-?\d+)", 60)
        A.expect(r"asom> ", 30)

        def chat(node, model, text):
            code, out = node.run(f'chat {model} "{text}"', 180)
            return {"exit": code, "out": out[-300:], "err": ""}

        def members(n):
            """The `cloud:` line of `mesh status` (a console has no --json): [{class, provider, kind, models}] reduced to what the line shows."""
            line = next(l for l in n.ok("mesh status", 60).splitlines() if l.startswith("cloud:"))
            return [{"class": mt.group(2), "provider": mt.group(1), "kind": "openai-compat", "models": ["?"] * int(mt.group(3))} for mt in re.finditer(r"(\S+) \((\w+), (\d+) models\)", line)]

        meta = {"label": fa.LABEL, "nodes": {"A": {"ip": "127.0.0.1"}, "B": {"ip": "127.0.0.2"}},
                "mockProvider": {"ip": "127.0.0.1", "port": mport, "provider": "openrouter", "model": "llama-3.3-70b", "onlyNode": "A"},
                "cloud": {"model": "llama-3.3-70b", "membersOnA": members(A), "membersOnB": members(B), "onA": [], "onB": None}}
        for i in range(2):
            meta["cloud"]["onA"].append(chat(A, "llama-3.3-70b", f"short answer {i}"))
        peer = chat(A, "stories15m", "tell me a story")
        meta["cloud"]["onB"] = chat(B, "llama-3.3-70b", "short answer from B")
        step("cloud-answers-on-A", all(c["exit"] == 0 and "canned" in c["out"] for c in meta["cloud"]["onA"]), f"exits {[c['exit'] for c in meta['cloud']['onA']]}, answer text from the mock: {'canned' in meta['cloud']['onA'][0]['out']}")
        step("peer-and-cloud-in-tandem-on-A", peer["exit"] == 0 and "tok0" in peer["out"], f"stories15m answered by the lending peer (exit {peer['exit']}, scripted engine text {'tok0' in peer['out']})")
        for n in nodes.values():
            n.close()
        # collect: ledgers, the nodes' stderr (the TEST ONLY banner), a run directory in the shape fleet_assert reads
        nds = []
        for name, h in homes.items():
            d = os.path.join(a.out, "nodes", name)
            os.makedirs(os.path.join(d, "home", "logs"), exist_ok=True)
            led = next(iter(sorted(__import__("glob").glob(os.path.join(h, "**", "ledger.jsonl"), recursive=True))), None)
            rows = [json.loads(l) for l in open(led, encoding="utf-8") if l.strip()] if led else []
            if led:
                shutil.copy2(led, os.path.join(d, "ledger.jsonl"))
            shutil.copy2(os.path.join(h, "node.err"), os.path.join(d, "home", "logs", "node.err"))
            nds.append({"name": name, "rows": rows, "dir": d})
        mlog = fa.read_mock_log(a.out)
        o = fa.Out()
        fa.override_banner_checks(o, nds, meta)
        fa.cloud_served_checks(o, nds, meta, mlog)
        fa.key_leak_mock_log_check(o, meta, mlog, key)
        # the key is in no file of either node (state, ledger, logs, the encrypted vault, tmp): the home directories are scanned whole
        files, hits = 0, []
        for h in homes.values():
            f_, h_ = fa.grep_tree(h, [key])
            files, hits = files + f_, hits + h_
        o.emit("PASS" if files > 20 and not hits else "FAIL", "key-leak-nodes-of-A-and-B", f"{files} files of both node homes, {len(hits)} contain the dummy key")
        ctrl = os.path.join(a.work, "planted")
        os.makedirs(ctrl, exist_ok=True)
        open(os.path.join(ctrl, "p.txt"), "w").write("x " + key)
        o.emit("PASS" if fa.grep_tree(ctrl, [key])[1] else "FAIL", "key-leak-grep-self-check", "the same grep finds a planted copy of the key")
        for st, nm, det in o.lines:
            results.append(st in ("PASS", "NOTE"))
        with open(os.path.join(a.out, "meta.json"), "w") as f:
            json.dump(meta, f, indent=1)
        with open(os.path.join(a.out, "cloud-local.json"), "w") as f:
            json.dump({"label": fa.LABEL, "lines": [{"status": s, "name": n, "detail": d} for s, n, d in o.lines], "mockRequests": len(mlog)}, f, indent=1)
        return 0 if all(results) else 1
    except m.Fail as e:
        print("FAIL scenario: " + str(e), file=sys.stderr)
        return 1
    finally:
        for n in nodes.values():
            try:
                n.close()
            except Exception:
                pass
        mock.terminate()
        os.environ.pop("ASOM_TESTKIT", None)


if __name__ == "__main__":
    sys.exit(main())
