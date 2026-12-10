#!/usr/bin/env python3
"""A dry run of mesh_bridge.py without Xcode: a third asom node plays the app (it joins pairing links, shows the six digits, borrows) and speaks the bridge's file protocol
exactly as MeshE2EUITests does. It proves the bridge, the En0Launcher (a lender that listens on a private LAN address and not on loopback) and the join logic; it proves
nothing about the iOS app. Linux or macOS; needs a private IPv4 address on this host (--ip) and a testkit lib directory with apple-ci-lender.jar in it (--lib).

    test_mesh_bridge.py --lib <dir> --ip 10.77.0.2 [--java java] [--host auto|mac]

Exit 0 only when: a wrong code is refused with nothing paired, the right code pairs two lenders, borrows are served by a lender (egress PEER), a killed lender fails over to the
other one, and every borrowed attempt id is found in a lender's own ledger as infer-served (the join).
"""
import argparse, json, os, re, subprocess, sys, tempfile, time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "..", "..", "desktop", "packaging", "ci"))
import mesh_two_process as m  # noqa: E402


def wait_file(path, timeout=120):
    end = time.time() + timeout
    while time.time() < end:
        if os.path.exists(path):
            return open(path, encoding="utf-8").read()
        time.sleep(0.2)
    raise m.Fail(f"timeout waiting for {path}")


def put(bridge, name, text="x"):
    tmp = os.path.join(bridge, name + ".tmp")
    open(tmp, "w", encoding="utf-8").write(text)
    os.replace(tmp, os.path.join(bridge, name))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--lib", required=True)
    ap.add_argument("--ip", required=True)
    ap.add_argument("--java", default="java")
    ap.add_argument("--host", default="auto")
    ap.add_argument("--keep", action="store_true")
    ap.add_argument("--runas", default="", help="a root dry run on Linux: a command prefix that starts the nodes as another user")
    a = ap.parse_args()
    work = tempfile.mkdtemp(prefix="asom-bridge-selftest-")
    bridge = os.path.join(work, "bridge")
    os.makedirs(bridge)
    os.chmod(work, 0o777)
    ns = argparse.Namespace(lib=a.lib, main="xyz.mdhv.asom.apple.ci.En0Launcher", java=a.java, jvm_opt=[], runas=a.runas)
    borrower_home = os.path.join(work, "app")
    os.makedirs(borrower_home)
    # the stand-in app is also an En0Launcher node: a node that only knows loopback cannot dial a LAN address
    app = m.Node(ns, "app", borrower_home, ["--bind-ip", a.ip, "--iface", "en0", "--host", a.host, "--local-busy"])
    br = subprocess.Popen([sys.executable, os.path.join(HERE, "mesh_bridge.py"), "--lib", a.lib, "--bridge", bridge, "--work", os.path.join(work, "lenders"), "--bind-ip", a.ip,
                           "--host", a.host, "--java", a.java, "--timeout", "600"] + (["--runas", a.runas] if a.runas else []))
    try:
        app.start()
        app.yes("mesh enable", r"Enable the mesh")
        app.yes("lan confirm en0", r"Confirm en0")
        ready = json.loads(wait_file(os.path.join(bridge, "ready.json"), 300))
        assert ready["ip"] == a.ip, ready

        def pair(x, n, wrong):
            put(bridge, f"{x}.want-uri.{n}")
            uri = wait_file(os.path.join(bridge, f"{x}.uri.{n}"), 60).strip()
            m_ip = re.search(r"([0-9]+\.[0-9]+\.[0-9]+\.[0-9]+):\d+", uri)
            if not m_ip or m_ip.group(1) != a.ip:
                raise m.Fail(f"the lender's link does not carry the LAN address {a.ip}: {uri[:200]}")
            app.send(f'pair join "{uri}"')
            mt, _ = app.expect(r"other device: (\d[\d ]*\d)", 60)
            digits = mt.group(1).replace(" ", "")
            app.expect(r"Pair with it\?", 30)
            app.send("y")
            put(bridge, f"{x}.sas.{n}", ("WRONG:" if wrong else "") + digits)
            if wrong:
                wait_file(os.path.join(bridge, f"{x}.refused.{n}"), 120)
            else:
                wait_file(os.path.join(bridge, f"{x}.paired.{n}"), 180)
            mx, _ = app.expect(r"exit=(-?\d+)", 120)
            app.expect(r"asom> ", 30)
            if (int(mx.group(1)) == 0) == wrong:
                raise m.Fail(f"{x}: the app side exit {mx.group(1)} does not match wrong={wrong}")

        pair("A", 1, True)
        if "no paired devices" not in app.ok("peers"):
            raise m.Fail("a wrong code left a peer in the app")
        print("ok   wrong code refused, nothing paired (both sides)")
        pair("A", 2, False)
        pair("B", 1, False)
        peers = app.ok("peers")
        tags = re.findall(r"tag=(\S+)", peers)
        if len(tags) != 2:
            raise m.Fail("expected two peers: " + peers[-300:])
        for t in tags:
            app.yes(f"peers grant {t} --route on", r"Grant ")
        print("ok   two lenders paired two-sided")

        app.ok("mesh trace on")
        for i in range(2):
            out = app.ok(f'chat stories15m "hello {i}"')
            if "tok0" not in out:
                raise m.Fail("not served by a lender: " + out[-200:])
        put(bridge, "A.kill.1")
        wait_file(os.path.join(bridge, "A.killed.1"), 60)
        out = app.ok('chat stories15m "after the kill"')
        if "tok0" not in out:
            raise m.Fail("no failover to the other lender: " + out[-300:])
        # the app's own mesh ledger: the infer-sent OUTCOME rows with status 200 (the same rows MeshE2EUITests reads from the Ledger screen)
        exp = os.path.join(work, "app-ledger.jsonl")
        app.ok(f"ledger export {exp}")
        ids = []
        for line in open(exp, encoding="utf-8", errors="replace"):
            if '"meshKind":"INFER_SENT"' in line and '"phase":"OUTCOME"' in line and '"status":200' in line:
                mt = re.search(r'"attemptId":"([^"]+)"', line)
                if mt and mt.group(1) not in ids:
                    ids.append(mt.group(1))
        if len(ids) < 3:
            raise m.Fail(f"the app ledger shows {len(ids)} served attempts (want 3 or more)")
        print(f"ok   3 borrows served by lenders, failover after the kill; attempt ids {len(ids)}")
        open(os.path.join(bridge, "attempts.txt"), "w").write("\n".join(ids) + "\n")
        put(bridge, "finish")
        code = br.wait(180)
        join = json.loads(open(os.path.join(bridge, "join.json")).read())
        print("join:", join)
        if code != 0 or join["joined"] != join["attempts"] or join["attempts"] < 3:
            raise m.Fail(f"the join failed (bridge exit {code}): {join}")
        print("ok   every borrowed attempt id is an infer-served row in a lender's own ledger")
        print("PASS test_mesh_bridge")
        return 0
    except m.Fail as e:
        print("FAIL", e, file=sys.stderr)
        try:
            print("--- app tail ---", app.tail(), file=sys.stderr)
        except Exception:
            pass
        return 1
    finally:
        try:
            app.close()
        except Exception:
            pass
        if br.poll() is None:
            br.kill()
        if not a.keep:
            import shutil
            shutil.rmtree(work, ignore_errors=True)
        else:
            print("kept", work)


if __name__ == "__main__":
    sys.exit(main())
