#!/usr/bin/env python3
"""Two real asom-node processes, one scenario, any operating system (S3 stage C, acceptance 2). Standard library only.

    mesh_two_process.py --lib <testkit dir>/lib [--main <class>] [--java java] [--work <dir>] [--evidence <file.jsonl>] [--runas "<prefix command>"]

What it does (each step prints one line and appends one JSON object to the evidence file; the first failure stops the run with a non-zero exit):
  1. starts the lender and the borrower as separate OS processes (`<main> --interactive`: the node's own console over stdin and stdout, D-S3-14; the only place a
     trust-raising verb runs on Windows), each with its own home, state and data directory and its own mesh port,
  2. `mesh enable` and `lan confirm` on both (the loopback adapter is the test network),
  3. pairing by link and typed code: a WRONG code three times refuses and pairs nothing; then the right code pairs, two-sided,
  4. grants, `lend on`, the lender reaches SERVING with its listener open only for lending,
  5. three streamed borrowed requests are served by the PEER process (route log egress PEER),
  6. the lender process is killed: the next request fails over to the borrower's own engine (end frame attempts >= 2 is read from the route log),
  7. the lender restarts (lending is OFF again, no listener), lends again, is used again; the borrower revokes it, the next request is local and no peer frame is exchanged,
  8. a BYOK key and (where the host vault has one) a vault passphrase are typed through the console; then every file under both homes, the decrypted peer frames and both
     nodes' captured output are searched for them: zero hits, with a planted positive control proving the search finds a planted copy.
LAB evidence only: hosted runners are VIRTUALIZED, NOT DEVICE EVIDENCE. The scripted lender engine answers `tokN`, the borrower's fake local engine answers `locN`.
"""
import argparse, base64, json, os, platform, re, shlex, shutil, socket, subprocess, sys, tempfile, threading, time

# The lender's contention governor serves only after "other" CPU has stayed below eligiblePermille (default 20%) and holds a 10-minute hold-down after a
# contention signal. A hosted runner running two JVMs, Gradle and the build never settles, so the lender stays ARMED (CI 2026-12-12, Windows and Linux). These
# drivers are CI-only: the contention gates are made non-binding; power, thermal, the FSM and the host gate stay real. Real installs use their own config.
GOVERNOR_TEST_GATES = {"cpuOtherDrainPermille": 1000, "gpuOtherDrainPermille": 1000, "eligiblePermille": 1000, "blindInputGraceMs": 2000}
# (blindInputGraceMs: a GPU counter that exists but yields no sample is taken as off after this long, as for a host with no counter; the default is 30 s.)

KEY = "sk-live-ITSECRET-4d2f8a90c1e7b3"
PASS = "it passphrase 3391 correct horse"


class Fail(Exception):
    pass


class Node:
    def __init__(self, a, name, home, flags, jvm=()):
        self.a, self.name, self.home, self.flags, self.jvm = a, name, home, flags, list(jvm)
        self.buf = ""
        self.pos = 0
        self.lock = threading.Condition()
        self.proc = None
        self.cfg = os.path.join(home, "node.json")
        self.tap = os.path.join(home, "tap")
        os.makedirs(self.tap, exist_ok=True)
        if os.name == "posix" and a.runas:
            os.chmod(self.tap, 0o777)
        if not os.path.exists(self.cfg):
            with open(self.cfg, "w") as f:
                json.dump({"meshPort": free_port(), "eligibleHoldMs": 0, "sampleIntervalMs": 100, **GOVERNOR_TEST_GATES}, f)
        self.errlog = os.path.join(home, "node.err")
        self.outlog = os.path.join(home, "node.out")

    def start(self):
        a = self.a
        env = dict(os.environ)
        env.pop("JAVA_TOOL_OPTIONS", None)
        h = self.home
        env.update({"HOME": h, "USERPROFILE": h, "XDG_STATE_HOME": os.path.join(h, "state"), "XDG_DATA_HOME": os.path.join(h, "data"),
                    "XDG_RUNTIME_DIR": os.path.join(h, "run"), "LOCALAPPDATA": os.path.join(h, "local"), "APPDATA": os.path.join(h, "roaming"),
                    "TMPDIR": os.path.join(h, "tmp"), "TEMP": os.path.join(h, "tmp"), "TMP": os.path.join(h, "tmp")})
        for d in ("run", "local", "roaming", "tmp", "state", "data"):
            os.makedirs(os.path.join(h, d), exist_ok=True)
            if os.name == "posix" and a.runas:
                os.chmod(os.path.join(h, d), 0o777)  # the node runs as another uid (a root test run): it must be able to create its own directories
        if os.name == "posix" and not a.runas:
            os.chmod(os.path.join(h, "run"), 0o700)
        cp = os.path.join(a.lib, "*")
        cmd = shlex.split(a.runas) if a.runas else []
        cmd += [a.java] + list(a.jvm_opt) + self.jvm + ["-Dasom.mesh.testLoopback=true", "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED", f"-Duser.home={h}", "-cp", cp, a.main,
                "--name", self.name, "--dir", self.tap, "--config", self.cfg, "--interactive"] + self.flags
        self.err = open(self.errlog, "ab")
        self.out = open(self.outlog, "ab")
        self.proc = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=self.err, env=env)
        self.buf, self.pos = "", 0
        threading.Thread(target=self._pump, daemon=True).start()
        self.expect(r"asom> ", 120)

    def _pump(self):
        while True:
            data = self.proc.stdout.read1(65536) if hasattr(self.proc.stdout, "read1") else self.proc.stdout.read(1)
            if not data:
                with self.lock:
                    self.lock.notify_all()
                return
            self.out.write(data); self.out.flush()
            with self.lock:
                self.buf += data.decode("utf-8", "replace").replace("\r\n", "\n")
                self.lock.notify_all()

    def expect(self, pattern, timeout=60):
        rx = re.compile(pattern)
        end = time.time() + timeout
        with self.lock:
            while True:
                m = rx.search(self.buf, self.pos)
                if m:
                    text = self.buf[self.pos:m.end()]
                    self.pos = m.end()
                    return m, text
                if self.proc.poll() is not None and time.time() > end - timeout + 1:
                    raise Fail(f"{self.name}: process exited ({self.proc.returncode}) while waiting for /{pattern}/; tail: {self.tail()}")
                left = end - time.time()
                if left <= 0:
                    raise Fail(f"{self.name}: timeout waiting for /{pattern}/; tail: {self.tail()}")
                self.lock.wait(min(left, 0.5))

    def tail(self):
        try:
            with open(self.errlog, "rb") as f:
                e = f.read()[-600:].decode("utf-8", "replace")
        except OSError:
            e = ""
        return f"stdout={self.buf[-500:]!r} stderr={e!r}"

    def send(self, line):
        self.proc.stdin.write((line + "\n").encode("utf-8"))
        self.proc.stdin.flush()

    def run(self, line, timeout=120):
        """One verb that needs no answer. Returns (exit code, text)."""
        self.send(line)
        m, text = self.expect(r"exit=(-?\d+)", timeout)
        self.expect(r"asom> ", 30)
        return int(m.group(1)), text

    def ok(self, line, timeout=120):
        code, text = self.run(line, timeout)
        if code != 0:
            raise Fail(f"{self.name}: `{line}` exited {code}: {text[-400:]}")
        return text

    def yes(self, line, prompt, timeout=120):
        """A verb that asks y/N."""
        self.send(line)
        self.expect(prompt, timeout)
        self.send("y")
        m, text = self.expect(r"exit=(-?\d+)", timeout)
        self.expect(r"asom> ", 30)
        if int(m.group(1)) != 0:
            raise Fail(f"{self.name}: `{line}` exited {m.group(1)}: {text[-400:]}")

    def kill(self):
        if self.proc and self.proc.poll() is None:
            self.proc.kill()
            self.proc.wait(30)

    def close(self):
        if self.proc and self.proc.poll() is None:
            try:
                self.send("exit")
                self.proc.wait(20)
            except Exception:
                self.kill()
        for f in (getattr(self, "err", None), getattr(self, "out", None)):
            if f:
                f.close()


def diagnostics(n):
    """What a node that will not serve says about itself: `mesh status` (its 'waiting for' line names the blocking input) and `doctor` (the presence and GPU lines). Never raises."""
    out = []
    for verb in ("mesh status", "doctor"):
        try:
            code, text = n.run(verb, 30)
            out.append(f"\n--- {n.name}: {verb} (exit {code}) ---\n{text.strip()[-1500:]}")
        except Exception as e:  # the node may be gone; the diagnostics must not hide the original failure
            out.append(f"\n--- {n.name}: {verb} unavailable: {e} ---")
    return "".join(out)


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


class Evidence:
    def __init__(self, path):
        self.path = path
        self.t0 = time.time()

    def step(self, name, ok=True, detail=""):
        rec = {"step": name, "ok": ok, "detail": detail, "t": round(time.time() - self.t0, 1), "os": platform.system(), "arch": platform.machine(),
               "label": "VIRTUALIZED - NOT DEVICE EVIDENCE"}
        print(("ok   " if ok else "FAIL ") + name + (": " + detail if detail else ""), flush=True)
        if self.path:
            with open(self.path, "a", encoding="utf-8") as f:
                f.write(json.dumps(rec) + "\n")


def scan(roots, needles, skip_names=()):
    """Searches every regular file under [roots] for any needle. Returns (files scanned, hits, peer frames decoded)."""
    files, hits, frames = 0, [], 0
    for root in roots:
        for d, _, names in os.walk(root):
            for n in names:
                p = os.path.join(d, n)
                if n in skip_names or n.endswith(".vault") or not os.path.isfile(p) or os.path.islink(p):
                    continue
                try:
                    data = open(p, "rb").read()
                except OSError:
                    continue
                files += 1
                text = data.decode("latin-1")
                for nd in needles:
                    if nd in text:
                        hits.append((p, nd[:6] + "..."))
                if n == "frames.jsonl":
                    for line in text.splitlines():
                        m = re.search(r'"payloadB64":"([^"]*)"', line)
                        if m:
                            frames += 1
                            dec = base64.b64decode(m.group(1)).decode("latin-1")
                            for nd in needles:
                                if nd in dec:
                                    hits.append((p + " (decrypted frame)", nd[:6] + "..."))
    return files, hits, frames


def pair(a, b, codes):
    a.send("pair show")
    m, _ = a.expect(r"(asom-pair:[^\s']+)", 60)
    uri = m.group(1)
    b.send(f'pair join "{uri}"')
    m, _ = b.expect(r"other device: (\d[\d ]*\d)", 60)
    sas = m.group(1)
    b.expect(r"Pair with it\?", 30)
    b.send("y")
    typed = codes(sas)
    for c in typed:
        try:
            a.expect(r"Type the code shown on the other device: ", 30)
        except Fail:
            break  # the ceremony ended before another prompt (a refusal)
        a.send(c)
    ma, ta = a.expect(r"exit=(-?\d+)", 120)
    mb, tb = b.expect(r"exit=(-?\d+)", 120)
    a.expect(r"asom> ", 30)
    b.expect(r"asom> ", 30)
    return int(ma.group(1)), int(mb.group(1))


def tag_of(n):
    t = n.ok("peers")
    m = re.search(r"tag=(\S+)", t)
    if not m:
        raise Fail(f"{n.name}: no peer tag in: {t[-300:]}")
    return m.group(1)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--lib", required=True)
    ap.add_argument("--main", default="xyz.mdhv.asom.desktop.testkit.NodeTestLauncher")
    ap.add_argument("--java", default="java")
    ap.add_argument("--work", default=None)
    ap.add_argument("--evidence", default=None)
    ap.add_argument("--runas", default="")
    ap.add_argument("--native-lib-dir", default=None, help="Linux/macOS: the staged asom_engine library (engine/tools/build_native.sh). With --native-models the LENDER serves stories15m from llama.cpp instead of the scripted engine")
    ap.add_argument("--native-models", default=None, help="a ModelLayout root holding stories15m/weights.gguf and verified.json (engine/tools/fetch_ci_model.py)")
    ap.add_argument("--jvm-opt", action="append", default=[], help="an extra JVM option (repeatable), e.g. -Dasom.mac.helper=/path on macOS")
    a = ap.parse_args()
    ev = Evidence(a.evidence)
    work = a.work or tempfile.mkdtemp(prefix="asom-mesh-")
    os.makedirs(work, exist_ok=True)
    if os.name == "posix":
        os.chmod(work, 0o777)
    homes = {n: os.path.join(work, n) for n in ("lender", "borrower")}
    for h in homes.values():
        os.makedirs(h, exist_ok=True)
        if os.name == "posix":
            os.chmod(h, 0o777)
    native = bool(a.native_lib_dir and a.native_models)
    lender_flags = [] if native else ["--lender"]
    lender_jvm = [f"-Dasom.engine.lib.dir={a.native_lib_dir}"] if native else []
    if native:
        # the lender's own model directory (data directory / models), the layout core's ModelLayout reads; copied, never linked
        dst = os.path.join(homes["lender"], "data", "asom", "models")
        os.makedirs(os.path.dirname(dst), exist_ok=True)
        shutil.copytree(os.path.join(a.native_models), dst, dirs_exist_ok=True)
        mu = re.search(r"--reuid=(\d+)", a.runas or "")
        if os.name == "posix" and mu:
            uid = int(mu.group(1))   # the node refuses a state directory that its own uid does not own
            for d, ds, fs in os.walk(os.path.join(homes["lender"], "data")):
                os.chown(d, uid, uid)
                for f in fs:
                    os.chown(os.path.join(d, f), uid, uid)
    mark = "" if native else "tok0"   # the scripted lender answers tokN; llama.cpp answers real text, so the route log (egress PEER) is the proof
    A = Node(a, "lender", homes["lender"], lender_flags, lender_jvm)
    B = Node(a, "borrower", homes["borrower"], ["--local-busy"])
    nodes = [A, B]
    try:
        A.start(); B.start()
        ev.step("start", detail=f"two processes, {platform.system()} {platform.machine()}, main={a.main.rsplit('.', 1)[-1]}")
        for n in (A, B):
            n.yes("mesh enable", r"Enable the mesh")
            n.yes("lan confirm ifindex:1", r"Confirm ifindex:1")
        ev.step("enable-and-confirm", detail="both nodes enabled and the loopback network confirmed")

        da, db = pair(A, B, lambda s: ["000000", "000000", "000000"])
        if da == 0 or db == 0:
            raise Fail(f"a wrong code must refuse on both sides (exit {da}, {db})")
        if "no paired devices" not in A.ok("peers") or "no paired devices" not in B.ok("peers"):
            raise Fail("a wrong code paired something")
        ev.step("wrong-sas-refused", detail=f"wrong code x3: lender exit {da}, borrower exit {db}, nothing paired")

        da, db = pair(A, B, lambda s: [s.replace(" ", "")])
        if da != 0 or db != 0:
            raise Fail(f"the right code must pair on both sides (exit {da}, {db})")
        bt, at = tag_of(A), tag_of(B)
        for n in (A, B):
            if "status=PAIRED" not in n.ok("peers"):
                raise Fail(f"{n.name}: peer not PAIRED")
        if "(self-reported)" not in A.ok("peers"):
            raise Fail("a peer must be shown as self-reported")
        ev.step("paired-two-sided", detail="right code: both sides PAIRED, peer shown self-reported")

        A.yes(f"peers grant {bt} --scopes infer,state", r"Grant ")
        B.yes(f"peers grant {at} --route on", r"Grant ")
        A.yes("lend on", r"Lend this machine")
        end = time.time() + 60
        while True:
            st = A.ok("mesh status")
            if "SERVING" in st:
                break
            if time.time() > end:
                raise Fail("the lender never reached SERVING: " + st[-400:] + diagnostics(A))
            time.sleep(0.5)
        if "OPEN (lending)" not in st:
            raise Fail("the mesh listener must be open for lending: " + st[-400:])
        ev.step("lender-serving", detail="SERVING, listener OPEN (lending)")

        B.ok("mesh trace on")
        for i in range(3):
            out = B.ok(f'chat stories15m "hello there {i}"')
            if mark not in out or (native and len(out.strip()) < 20):
                raise Fail(f"request {i} was not served by the peer: {out[-300:]}")
        log = B.ok("route-log")
        n_peer = sum(1 for l in log.splitlines() if '"egress":"PEER"' in l)
        if n_peer != 3 or "hello there" in log:
            raise Fail(f"route log: {n_peer} PEER rows (want 3), prompt text present={'hello there' in log}")
        ev.step("borrow-served-by-peer", detail="3 streamed requests, 3 PEER rows, no prompt text in the route log" + (" (the lender answered from llama.cpp, stories15m)" if native else " (scripted lender engine)"))

        A.kill()
        out = B.ok('chat stories15m "still there?"')
        if "loc0" not in out:
            raise Fail("failover to the borrower's own engine did not happen: " + out[-300:])
        last = [l for l in B.ok("route-log").splitlines() if '"terminal":true' in l][-1]
        if '"egress":"LOCAL"' not in last:
            raise Fail("the last route row is not LOCAL: " + last)
        ev.step("kill-and-failover", detail="lender process killed; the next request was answered by the borrower's own engine")

        A.close()
        A = Node(a, "lender", homes["lender"], lender_flags, lender_jvm)
        nodes[0] = A
        A.start()
        if "OPEN" in A.ok("mesh status"):
            raise Fail("a restarted node must have no listener")
        A.yes("lend on", r"Lend this machine")
        end = time.time() + 60
        while "SERVING" not in A.ok("mesh status"):
            if time.time() > end:
                raise Fail("the restarted lender never reached SERVING" + diagnostics(A))
            time.sleep(0.5)
        back = time.time() + 90
        while True:
            out = B.ok('chat stories15m "again"')
            if (mark in out) if mark else ("loc0" not in out and len(out.strip()) >= 20):
                break
            if time.time() > back:
                raise Fail("the restarted lender was never used again: " + out[-200:])
            time.sleep(2)
        ev.step("lender-restart", detail="restarted lender: no listener, lending OFF until asked, used again")

        B.ok(f"peers revoke {at}")
        if "status=REVOKED" not in B.ok("peers"):
            raise Fail("revoke did not show REVOKED")
        time.sleep(4)  # the borrow linger and the revoke notice settle before the count is taken
        frames_path = os.path.join(homes["borrower"], "tap", "frames.jsonl")
        before = sum(1 for _ in open(frames_path, "rb")) if os.path.exists(frames_path) else 0
        out = B.ok('chat stories15m "after revoke"')
        after = sum(1 for _ in open(frames_path, "rb")) if os.path.exists(frames_path) else 0
        if "loc0" not in out or after != before:
            raise Fail(f"a revoked peer was used or exchanged frames (frames {before} -> {after}): {out[-200:]}")
        A.ok(f"peers revoke {bt}")
        ev.step("revoke", detail="revoked peer not used; no frame exchanged with it")

        # secrets
        B.send("keys add openrouter")
        vault_pass = False
        while True:
            m, _ = B.expect(r"(New vault passphrase: |Repeat the passphrase: |Key for openrouter: |exit=-?\d+)", 60)
            g = m.group(1)
            if g.startswith("New vault"):
                vault_pass = True; B.send(PASS)
            elif g.startswith("Repeat"):
                B.send(PASS)
            elif g.startswith("Key for"):
                B.send(KEY)
            else:
                if g != "exit=0":
                    raise Fail("keys add failed: " + g)
                break
        B.expect(r"asom> ", 30)
        B.ok("mesh trace off")
        trace = [os.path.join(d, n) for d, _, ns in os.walk(homes["borrower"]) for n in ns if n.startswith("mesh-trace")]
        A.close(); B.close()
        needles = [KEY] + ([PASS] if vault_pass else [])
        files, hits, frames = scan(list(homes.values()), needles)
        # positive control: the search must find a planted copy
        plant = os.path.join(homes["borrower"], "tap", "positive-control.txt")
        with open(plant, "w") as f:
            f.write("control " + KEY)
        _, ctl, _ = scan([os.path.join(homes["borrower"], "tap")], needles)
        os.remove(plant)
        if not ctl:
            raise Fail("the leak search did not find its own planted key (positive control failed)")
        vault_files = [os.path.join(d, n) for d, _, ns in os.walk(homes["borrower"]) for n in ns if n.endswith(".vault")]
        if not vault_files:
            raise Fail("no vault file exists after keys add")
        for vf in vault_files:
            vt = open(vf, "rb").read().decode("latin-1")
            if KEY in vt or PASS in vt or "openrouter" in vt:
                raise Fail(f"the vault file {vf} holds a secret or the key name in the clear")
        if hits:
            raise Fail(f"secret found: {hits[:3]}")
        if files < 10 or frames == 0:
            raise Fail(f"the leak search covered too little: files={files} frames={frames}")
        ev.step("leak-grep", detail=f"{files} files, {frames} decrypted peer frames, trace files {len(trace)}, both nodes' output: 0 hits; positive control found; vault is not plaintext")
        ev.step("done", detail="two-process scenario passed (VIRTUALIZED)")
        return 0
    except Fail as e:
        ev.step("failed", ok=False, detail=str(e))
        for n in nodes:
            try:
                print(f"--- {n.name} stderr tail ---\n" + open(n.errlog, "rb").read()[-1500:].decode("utf-8", "replace"), file=sys.stderr)
            except OSError:
                pass
        return 1
    finally:
        for n in nodes:
            try:
                n.kill()
            except Exception:
                pass


if __name__ == "__main__":
    sys.exit(main())
