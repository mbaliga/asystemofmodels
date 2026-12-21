#!/usr/bin/env python3
"""The host side of the iPhone/iPad mesh UI test (s3-apple-app, .github/workflows/apple-mesh-app.yml). Python 3 standard library only.

    mesh_bridge.py --lib <testkit lib dir holding apple-ci-lender.jar> --bridge <dir> --work <dir> --bind-ip <runner LAN IPv4>
                   [--host mac|auto] [--java java] [--jvm-opt=X]... (the = form is required for values starting with -) [--native-lib-dir D --native-models M] [--timeout S]

What it is: two REAL asom desktop nodes (the lenders, "A" and "B"; apple/App/ci/lender/En0Launcher, the same NodeMain wiring as NodeTestLauncher but listening on the
runner's own private LAN address instead of loopback) and a directory of small files through which the XCUITest, which runs as a separate process in the simulator, asks
the nodes for things. The node's own interactive console is the only way a node's trust is raised (D-S3-14), so this script drives that console exactly as
desktop/packaging/ci/mesh_two_process.py does (its `Node` class is imported, not copied).

Protocol (files in --bridge; the test writes a file, the bridge answers with another; every answer is written atomically):
    ready.json                         bridge -> test   {"ip": ..., "lenders": ["A","B"]}
    Every command and answer carries a number n (1, 2, ...) so that a lender can be asked again: <X>.<verb>.<n>.
    <X>.want-uri.<n>   (any content)   test -> bridge   lender X shows a pairing link (`pair show`)
    <X>.uri.<n>                        bridge -> test   the asom-pair: link
    <X>.sas.<n>        "123456" or "WRONG:123456"       the six digits the APP shows. WRONG: the lender types a different code three times.
    <X>.paired.<n> | <X>.refused.<n>   bridge -> test   after the right code: both sides PAIRED, grants made, the lender SERVING. After a wrong code: nothing paired.
    <X>.kill.<n>                       test -> bridge   export the lender's ledger, then kill the process (a lost lender)
    <X>.killed.<n>                     bridge -> test
    attempts.txt                       test -> bridge   one attemptId per line: the app's served borrows
    finish                             test -> bridge   export what is left, join, write join.json, exit
    join.json                          bridge -> test   {"attempts": n, "joined": n, "missing": [...]} ; exit status 0 only when every attempt joined and n > 0
LAB evidence: the hosted runner is virtualized; this is NOT device evidence.
"""
import argparse, json, os, re, signal, sys, time

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.abspath(os.path.join(HERE, "..", "..", ".."))
sys.path.insert(0, os.path.join(REPO, "desktop", "packaging", "ci"))
import mesh_two_process as m  # noqa: E402  (the repo's own two-process driver: Node, Fail)

MAIN = "xyz.mdhv.asom.apple.ci.En0Launcher"
NAMES = {"A": "asom-lender-a", "B": "asom-lender-b"}


def private_tree(root, leaf):
    """Create `leaf` (and every missing directory between `root` and it) as 0700, and force 0700 on all of them. The node refuses to start when a state directory
    under its HOME grants group or other access (MacPlatform.prepare -> MacPaths.privateDirProblems, exit 78); it creates missing ones 0700 itself, but a directory
    this harness pre-creates (the staged models) must already be private. `root` (the node's HOME) keeps its own mode."""
    rel = os.path.relpath(leaf, root)
    cur = root
    for part in rel.split(os.sep):
        cur = os.path.join(cur, part)
        os.makedirs(cur, mode=0o700, exist_ok=True)
        os.chmod(cur, 0o700)


def private_walk(top):
    """chmod 0700 `top` and every directory below it (copytree copies the source's 0755 directory modes)."""
    os.chmod(top, 0o700)
    for dp, dns, _ in os.walk(top):
        for d in dns:
            os.chmod(os.path.join(dp, d), 0o700)


def write_atomic(path, text):
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        f.write(text)
    os.replace(tmp, path)


def has_engine(status):
    """`mesh status` (MeshCli.renderStatus) prints the line `lending:     <FSM>   engine true|false`: no colon or equals sign. (The earlier pattern demanded one, so a node
    with a working native engine was rejected: CI run 155691460633.) The JSON forms `"engine": true` / `engine=true` are accepted too."""
    return re.search(r'\bengine"?\s*[:=]?\s*true\b', status) is not None


def answer_code_prompts(n, shown, wrong, max_sends=6):
    """Answer the lender's "Type the code shown on the other device: " prompts until the verb prints `exit=<n>`; returns that match.

    Why not "send exactly three wrong codes": MeshControlHandler.pairShow re-prompts while the pairing handle still reads AWAIT_TYPED_CODE, and it looks 150 ms after each code. With the
    real network and engine (hosted run 156745305619, iPhone and iPad) the third wrong code had not yet aborted the ceremony 150 ms later, so the node printed a FOURTH prompt and blocked
    in readLine; the bridge had sent three codes, waited 120 s for exit= and failed, and the app (still "Waiting for the other device") never reached mesh.pair.failed. A wrong run keeps
    answering with a wrong code (never the right one); a right run repeats the right code if the node asks again before it saw the approval. Bounded by `max_sends`."""
    bad = f"{(int(shown) + 1) % 1000000:06d}"
    sends = 0
    while True:
        mt, _ = n.expect(r"Type the code shown on the other device: |exit=(-?\d+)", 120)
        if mt.group(1) is not None:
            return mt
        if sends >= max_sends:
            raise m.Fail(f"the lender asked for the code {sends + 1} times; the ceremony never ended")
        n.send(bad if wrong else shown)
        sends += 1


class Bridge:
    def __init__(self, a):
        self.a = a
        self.dir = a.bridge
        os.makedirs(self.dir, exist_ok=True)
        os.makedirs(a.work, exist_ok=True)
        if os.name == "posix" and a.runas:
            os.chmod(a.work, 0o777)  # the nodes run as another user and write their ledger exports here
        self.nodes = {}
        self.exports = {}  # lender -> exported ledger path
        self.seen = set()
        self.native = bool(a.native_lib_dir and a.native_models)

    def log(self, s):
        print(f"[bridge {time.strftime('%H:%M:%S')}] {s}", flush=True)

    def start_lender(self, x):
        a = self.a
        home = os.path.join(a.work, "lender-" + x.lower())
        os.makedirs(home, exist_ok=True)
        if os.name == "posix" and a.runas:
            os.chmod(home, 0o777)
        native = self.native
        flags = ["--bind-ip", a.bind_ip, "--iface", "en0", "--host", a.host] + ([] if native else ["--lender"])
        jvm = [f"-Dasom.engine.lib.dir={a.native_lib_dir}"] if native else []
        if native:
            # the node's models root is <dataDir>/models, and dataDir depends on the host: --host mac (MacMode.DEV, no Team ID) is
            # $HOME/Library/Application Support/xyz.mdhv.asom-dev (MacPaths.layout DEV_DIR); auto/Linux is the XDG layout.
            if a.host == "mac":
                dst = os.path.join(home, "Library", "Application Support", "xyz.mdhv.asom-dev", "models")
            else:
                dst = os.path.join(home, "data", "asom", "models")
            private_tree(home, os.path.dirname(dst))
            import shutil
            shutil.copytree(a.native_models, dst, dirs_exist_ok=True)
            private_walk(dst)
            if not any("stories15m" in f for f in os.listdir(dst)):
                raise m.Fail(f"{x}: no stories15m file under {dst} (native models: {sorted(os.listdir(dst))})")
        n = m.Node(a, NAMES[x], home, flags, jvm)
        n.start()
        n.yes("mesh enable", r"Enable the mesh")
        n.yes("lan confirm en0", r"Confirm en0")
        self.nodes[x] = n
        if native:
            # a lender that came up without its engine would fail every borrow later, at the app; fail here instead
            st = n.ok("mesh status")
            if not has_engine(st):
                raise m.Fail(f"{x}: the lender has no local engine (stories15m not loaded): {st[-300:]}")
        self.log(f"lender {x} up on {a.bind_ip}")

    def want_uri(self, x, n_):
        n = self.nodes[x]
        n.send("pair show")
        mt, _ = n.expect(r"(asom-pair:[^\s']+)", 60)
        write_atomic(os.path.join(self.dir, f"{x}.uri.{n_}"), mt.group(1))
        self.log(f"{x}: pairing link shown (length {len(mt.group(1))})")

    def sas(self, x, content, n_):
        n = self.nodes[x]
        wrong = content.startswith("WRONG:")
        shown = re.sub(r"\D", "", content.split(":", 1)[1] if wrong else content)
        if len(shown) != 6:
            raise m.Fail(f"{x}: the code from the app is not six digits: {content!r}")
        mt = answer_code_prompts(n, shown, wrong)
        n.expect(r"asom> ", 30)
        code = int(mt.group(1))
        if wrong:
            if code == 0:
                raise m.Fail(f"{x}: a WRONG code paired")
            if "no paired devices" not in n.ok("peers"):
                raise m.Fail(f"{x}: a wrong code left a peer behind")
            write_atomic(os.path.join(self.dir, f"{x}.refused.{n_}"), f"lender exit {code}; nothing paired")
            self.log(f"{x}: wrong code refused (exit {code})")
            return
        if code != 0:
            raise m.Fail(f"{x}: the right code did not pair (exit {code})")
        peers = n.ok("peers")
        if "status=PAIRED" not in peers:
            raise m.Fail(f"{x}: the peer is not PAIRED: {peers[-300:]}")
        tag = re.search(r"tag=(\S+)", peers)
        if not tag:
            raise m.Fail(f"{x}: no peer tag in {peers[-300:]}")
        n.yes(f"peers grant {tag.group(1)} --scopes infer,state", r"Grant ")
        n.yes("lend on", r"Lend this machine")
        end = time.time() + 60
        while "SERVING" not in n.ok("mesh status"):
            if time.time() > end:
                raise m.Fail(f"{x}: the lender never reached SERVING")
            time.sleep(0.5)
        if self.native and not has_engine(n.ok("mesh status")):
            raise m.Fail(f"{x}: SERVING but no local engine (stories15m would not be answered)")
        write_atomic(os.path.join(self.dir, f"{x}.paired.{n_}"), "paired two-sided, lender SERVING")
        self.log(f"{x}: paired, granted, SERVING")

    def export(self, x):
        n = self.nodes[x]
        path = os.path.join(self.a.work, f"ledger-{x.lower()}.jsonl")
        if os.path.exists(path):
            os.remove(path)
        n.ok(f"ledger export {path}")
        self.exports[x] = path
        return path

    def kill(self, x, n_):
        try:
            self.export(x)
        except m.Fail as e:
            self.log(f"{x}: ledger export before kill failed: {e}")
        self.nodes[x].kill()
        write_atomic(os.path.join(self.dir, f"{x}.killed.{n_}"), "killed")
        self.log(f"{x}: killed")

    def finish(self):
        for x, n in self.nodes.items():
            if x not in self.exports and n.proc is not None and n.proc.poll() is None:
                self.export(x)
        text = ""
        for x, p in self.exports.items():
            try:
                text += open(p, encoding="utf-8", errors="replace").read() + "\n"
            except OSError:
                pass
        ids = []
        ap = os.path.join(self.dir, "attempts.txt")
        if os.path.exists(ap):
            ids = [l.strip() for l in open(ap, encoding="utf-8") if l.strip()]
        # the lender's own rows: an infer-served OUTCOME row with status 200 per served attempt (the export writes the closed names in capitals)
        served = [l for l in text.splitlines() if '"meshKind":"INFER_SERVED"' in l and '"phase":"OUTCOME"' in l and '"status":200' in l]
        missing = [i for i in ids if not any(f'"attemptId":"{i}"' in l for l in served)]
        res = {"attempts": len(ids), "joined": len(ids) - len(missing), "missing": missing, "lenderServedRows": len(served), "exports": sorted(self.exports)}
        write_atomic(os.path.join(self.dir, "join.json"), json.dumps(res))
        self.log(f"join: {res}")
        return 0 if ids and not missing else 1

    def run(self):
        a = self.a
        try:
            for x in ("A", "B"):
                self.start_lender(x)
            write_atomic(os.path.join(self.dir, "ready.json"), json.dumps({"ip": a.bind_ip, "lenders": ["A", "B"]}))
            deadline = time.time() + a.timeout
            while time.time() < deadline:
                for name in sorted(os.listdir(self.dir)):
                    if name in self.seen or name.endswith(".tmp"):
                        continue
                    path = os.path.join(self.dir, name)
                    if name == "finish":
                        self.seen.add(name)
                        return self.finish()
                    mt = re.match(r"^([AB])\.(want-uri|sas|kill)\.(\d+)$", name)
                    if not mt or mt.group(1) not in self.nodes:
                        continue
                    self.seen.add(name)
                    x, verb, n_ = mt.group(1), mt.group(2), mt.group(3)
                    if verb == "want-uri":
                        self.want_uri(x, n_)
                    elif verb == "sas":
                        self.sas(x, open(path, encoding="utf-8").read().strip(), n_)
                    else:
                        self.kill(x, n_)
                time.sleep(0.2)
            self.log("TIMEOUT: the test never wrote `finish`")
            return 2
        except m.Fail as e:
            self.log(f"FAIL: {e}")
            write_atomic(os.path.join(self.dir, "bridge.failed"), str(e))
            return 1
        finally:
            for n in self.nodes.values():
                try:
                    n.close() if n.proc and n.proc.poll() is None else None
                except Exception:
                    pass
                try:
                    n.kill()
                except Exception:
                    pass


def build_parser():
    ap = argparse.ArgumentParser()
    ap.add_argument("--lib", required=True)
    ap.add_argument("--bridge", required=True)
    ap.add_argument("--work", required=True)
    ap.add_argument("--bind-ip", required=True)
    ap.add_argument("--host", default="auto", choices=["auto", "mac"])
    ap.add_argument("--java", default="java")
    ap.add_argument("--jvm-opt", action="append", default=[])
    ap.add_argument("--native-lib-dir", default=None)
    ap.add_argument("--native-models", default=None)
    ap.add_argument("--timeout", type=int, default=2400)
    ap.add_argument("--runas", default="", help="a command prefix that starts the nodes as another user (a root dry run on Linux only)")
    return ap


def main():
    # argparse refuses a value that starts with "-" after a separate "--jvm-opt" token ("expected one argument", exit 2, before ready.json is ever written):
    # callers MUST pass --jvm-opt=-Dkey=value (apple/App/ci/test_mesh_bridge_args.py pins this).
    a = build_parser().parse_args()
    a.main = MAIN
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(143))  # run the cleanup (kill both lenders) when the workflow stops us
    pass
    a.jvm_opt = list(a.jvm_opt)
    return Bridge(a).run()


if __name__ == "__main__":
    sys.exit(main())
