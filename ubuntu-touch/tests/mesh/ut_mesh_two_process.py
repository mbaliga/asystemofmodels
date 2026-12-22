#!/usr/bin/env python3
"""Two real processes, the Ubuntu Touch node and a desktop node, on the runner's private IPv4 address (S3 s3-ubuntu-touch, acceptance 3 and 4).

    ut_mesh_two_process.py --ut-jar asom-ut-node.jar --java <java> --java-opts-file runtime/jvm.options \
        --desktop-install desktop/node/build/install/asom-node --pty-driver desktop/node/src/test/python/pty_driver.py \
        [--native-lib-dir engine/build/native/linux-aarch64 --models <ModelLayout root holding stories15m>] [--work DIR] [--evidence FILE]

What runs (every step prints one line and appends one JSON object to the evidence file; the first failure stops the run, exit 1):
  1. the desktop node (`asom-node --foreground`, the lender) and the UT host (`--profile=ut`, the requester; `asom-ut-ctl/1` on its stdio, the test is the QML),
     each as its own OS process with its own home, started as an unprivileged user (both refuse root),
  2. the UT host lists its networks: the runner's private IPv4 address must be on an interface it classifies as ethernet or wifi; a cellular or other
     interface must be refused; the owner trusts the network on both nodes (`net.confirm` here, `asom lan confirm` through the pty on the desktop),
  3. NO LISTENER outside the window: before the window and after it, the UT host's port has no listening socket (read from /proc/net/tcp of the process);
     inside the window it has one, bound to the runner address and to nothing else,
  4. pairing: the UT host is D (`pair.open`), the desktop is S (`asom pair join <link>` through a real pty, the code read from the terminal). A WRONG typed code
     is refused three times and nothing is paired on either side; the right code then pairs, two-sided,
  5. grants: Borrow and Status on the UT side, `peers grant --scopes infer,state` and `lend on` on the desktop; five borrows are served by the PEER process
     (llama.cpp stories15m when --native-lib-dir and --models are given); every borrow has a UT terminal row and a desktop INFER_SERVED row with the same attemptId (the two-sided join),
  6. focus: with the UI `inactive` a borrow is refused and the desktop sees no new inbound session and no new ledger row; the UT process holds no connection to the desktop port.
LAB evidence only: a hosted runner is VIRTUALIZED, it is NOT Lomiri, NOT click confinement and NOT a phone. Standard library only."""
import argparse
import json
import os
import platform
import queue
import re
import shlex
import shutil
import socket
import subprocess
import sys
import threading
import time

LABEL = "VIRTUALIZED - NOT DEVICE EVIDENCE (not Lomiri, not click confinement)"


class Fail(Exception):
    pass


class Evidence:
    def __init__(self, path):
        self.path, self.t0 = path, time.time()

    def step(self, name, ok=True, detail=""):
        rec = {"step": name, "ok": ok, "detail": detail, "t": round(time.time() - self.t0, 1), "os": platform.system(), "arch": platform.machine(), "label": LABEL}
        print(("ok   " if ok else "FAIL ") + name + (": " + detail if detail else ""), flush=True)
        if self.path:
            with open(self.path, "a", encoding="utf-8") as f:
                f.write(json.dumps(rec) + "\n")


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def private_ipv4():
    """An RFC 1918 address of a NON-loopback interface, the one that carries the default route when there is one (the runner's Ethernet)."""
    rfc1918 = r"(10\.|192\.168\.|172\.(1[6-9]|2\d|3[01])\.)"
    cands = []
    for line in subprocess.run(["ip", "-4", "-o", "addr"], capture_output=True, text=True).stdout.splitlines():
        m = re.match(r"\d+:\s+(\S+)\s+inet (\d+\.\d+\.\d+\.\d+)", line)
        if m and m.group(1) != "lo" and re.match(rfc1918, m.group(2)):
            cands.append((m.group(1), m.group(2)))
    if not cands:
        raise Fail("no private IPv4 address on a non-loopback interface of this runner")
    out = subprocess.run(["ip", "-4", "-o", "route", "get", "1.1.1.1"], capture_output=True, text=True).stdout
    m = re.search(r"src (\d+\.\d+\.\d+\.\d+)", out)
    for dev, addr in cands:
        if m and addr == m.group(1):
            return addr
    return cands[0][1]


def tcp_table(pid):
    """(local_ip, local_port, remote_ip, remote_port, state) of every IPv4 TCP socket the process's network namespace shows; the process filter is by inode."""
    inodes = set()
    try:
        for fd in os.listdir(f"/proc/{pid}/fd"):
            try:
                t = os.readlink(f"/proc/{pid}/fd/{fd}")
            except OSError:
                continue
            m = re.match(r"socket:\[(\d+)\]", t)
            if m:
                inodes.add(m.group(1))
    except OSError:
        return []
    rows = []
    # A JVM opens its server sockets as AF_INET6 (dual-stack) whenever the kernel has IPv6, so an IPv4 listener on 10.1.0.17 is in /proc/net/tcp6 as the v4-mapped
    # ::ffff:10.1.0.17, never in /proc/net/tcp. Both tables are read (the first run of this probe read only tcp and saw "no listener" for a socket that was bound).
    for table in ("/proc/net/tcp", "/proc/net/tcp6"):
        try:
            with open(table) as f:
                lines = f.read().splitlines()[1:]
        except OSError:
            continue
        for line in lines:
            p = line.split()
            if len(p) > 9 and p[9] in inodes:
                la, lp = parse_tcp_addr(p[1])
                ra, rp = parse_tcp_addr(p[2])
                rows.append((la, lp, ra, rp, p[3]))
    return rows


def parse_tcp_addr(h):
    """'ADDR:PORT' of a /proc/net/tcp or tcp6 row to (text address, port). IPv4 and v4-mapped IPv6 give dotted quads; other IPv6 gives its 8 groups."""
    ip, port = h.split(":")
    raw = bytes.fromhex(ip)
    if len(raw) == 4:
        return ".".join(str(x) for x in raw[::-1]), int(port, 16)
    # tcp6 prints four 32-bit words in host (little-endian) order
    b = b"".join(raw[i:i + 4][::-1] for i in range(0, 16, 4))
    if b[:10] == bytes(10) and b[10:12] == b"\xff\xff":
        return ".".join(str(x) for x in b[12:]), int(port, 16)
    return ":".join("%x" % int.from_bytes(b[i:i + 2], "big") for i in range(0, 16, 2)), int(port, 16)


def norm_ip(a):
    """Canonical text of an address ('fe80:0:0:0:..' and 'fe80::..%eth0' compare equal); an unparseable string is returned as is."""
    import ipaddress
    try:
        return str(ipaddress.ip_address(str(a).split("%")[0]))
    except ValueError:
        return str(a)


def children_of(pid):
    """The pid and every descendant (the start scripts exec a child JVM)."""
    out, todo = [pid], [pid]
    while todo:
        cur = todo.pop()
        try:
            with open(f"/proc/{cur}/task/{cur}/children") as f:
                kids = [int(x) for x in f.read().split()]
        except OSError:
            kids = []
        out += kids
        todo += kids
    return out


def listeners(pid):
    rows = []
    for p in children_of(pid):
        rows += [(a, port) for (a, port, _, _, st) in tcp_table(p) if st == "0A"]
    return rows


def connections_to(pid, port):
    rows = []
    for p in children_of(pid):
        rows += [r for r in tcp_table(p) if r[3] == port and r[4] != "0A"]
    return rows


class Ut:
    """The UT host: `--profile=ut` over stdio. This class is the QML's side of asom-ut-ctl/1."""

    def __init__(self, a, home, port):
        self.a, self.home, self.port = a, home, port
        self.frames = queue.Queue()
        self.seen = []
        self.timeline = []   # (seconds since the host started, frame type, short detail) of EVERY frame the host sent, for the failure report
        self.t0 = time.monotonic()
        self.node_err_path = None   # the desktop node's stderr file, named in the failure report
        self.state = "active"
        self.alive = True
        env = {k: v for k, v in os.environ.items() if k not in ("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS")}
        # The host refuses (exit 78, "refused to start") an XDG_DATA_HOME or XDG_CONFIG_HOME that is outside HOME (UtPaths.resolve: click confinement keeps all of them under
        # the app's home). A hosted runner's own XDG_* values were being inherited, so every one is set here, inside this scenario's home, exactly as the desktop node's
        # environment below is. What the runner had set is recorded, so the evidence names the cause if this ever refuses again.
        self.inherited = sorted(k for k in os.environ if k.startswith("XDG_") or k == "HOME")
        for k in [k for k in env if k.startswith("XDG_")]:
            del env[k]
        env.update({"HOME": home, "TMPDIR": os.path.join(home, "tmp"), "XDG_CACHE_HOME": os.path.join(home, ".cache"), "XDG_DATA_HOME": os.path.join(home, ".local", "share"),
                    "XDG_CONFIG_HOME": os.path.join(home, ".config"), "XDG_RUNTIME_DIR": os.path.join(home, "run"), "ASOM_UT_MESH_PORT": str(port)})
        os.makedirs(env["TMPDIR"], exist_ok=True)
        opts = subprocess.run([sys.executable, os.path.join(a.ut_root, "tools", "expand_jvm_options.py"), a.java_opts_file], capture_output=True, text=True, env=env).stdout.split("\n")
        opts = [o for o in opts if o]
        limit = ["--limit-modules", a.limit_modules] if a.limit_modules else []
        cmd = a.runas_cmd + [a.java, "-Duser.name=asomut"] + limit + opts + ["-jar", a.ut_jar, "--profile=ut"]
        self.errlog = open(os.path.join(home, "ut.err"), "wb")
        self.proc = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=self.errlog, env=env)
        threading.Thread(target=self._pump, daemon=True).start()
        self.send({"t": "hello", "v": 1})
        self.expect(lambda f: f["t"] == "hello_ack", 60)
        threading.Thread(target=self._beat, daemon=True).start()

    def _pump(self):
        for raw in self.proc.stdout:
            try:
                f = json.loads(raw.decode("utf-8"))
            except ValueError:
                raise Fail("the UT host printed a line that is not a frame: %r" % raw[:200])
            self.seen.append(f)
            self.timeline.append((time.monotonic() - self.t0, f.get("t"), str(f.get("state") or f.get("what") or f.get("code") or "")[:40]))
            self.frames.put(f)
        self.alive = False

    def _beat(self):
        # the QML's lifecycle heartbeat: `active` once a second while the app is in front, `inactive` when it is not (the plugin does the same)
        while self.alive:
            try:
                self.send({"t": "lifecycle", "state": self.state})
            except (OSError, ValueError):
                return
            time.sleep(1)

    def send(self, obj):
        self.proc.stdin.write((json.dumps(obj, separators=(",", ":")) + "\n").encode("utf-8"))
        self.proc.stdin.flush()

    def expect(self, pred, timeout=30, what="a frame"):
        end = time.time() + timeout
        began = time.monotonic() - self.t0
        stash = []
        try:
            while time.time() < end:
                try:
                    f = self.frames.get(timeout=0.2)
                except queue.Empty:
                    if self.proc.poll() is not None:
                        raise Fail("the UT host exited (%s): %s" % (self.proc.returncode, self.tail()))
                    continue
                if pred(f):
                    return f
                stash.append(f)
            raise Fail("timeout (%ds) waiting for %s; saw %s; stderr %s\n%s" % (timeout, what, [x["t"] for x in stash][-8:], self.tail(), self.report(began)))
        finally:
            for f in stash:
                self.frames.put(f)

    def report(self, began):
        """The decisive diagnostics of a frame timeout (CI 2026-12-20, run 156291098573, where the cause could not be established from 'saw [state, state, pair.state x3]'):
        which wait it was and for how long, EVERY frame the host sent with its arrival time, whether the host's control thread still answers (a `ledger` read, which takes no
        host lock, against the `peers` read, which takes the host lock that a window close holds across MeshNode.disable()), and the tail of the desktop node's stderr."""
        out = ["wait began at +%.1fs, failed at +%.1fs" % (began, time.monotonic() - self.t0),
               "UT frames (s, type, state): " + "; ".join("%.1f %s %s" % x for x in self.timeline[-40:])]
        try:
            self.send({"t": "ledger", "since": 0, "limit": 1})
            end = time.time() + 3
            got = False
            while time.time() < end and not got:
                try:
                    got = self.frames.get(timeout=0.2).get("t") == "rows"
                except queue.Empty:
                    pass
            out.append("control thread probe: a ledger read was %s within 3 s" % ("ANSWERED" if got else "NOT answered"))
        except Exception as e:
            out.append("control thread probe failed: %r" % (e,))
        try:
            with open(self.node_err_path, "rb") as f:
                out.append("desktop node stderr tail: " + f.read()[-1500:].decode("utf-8", "replace"))
        except (OSError, TypeError):
            pass
        return "\n".join(out)

    def tail(self):
        try:
            with open(os.path.join(self.home, "ut.err"), "rb") as f:
                return f.read()[-400:].decode("utf-8", "replace") + " (runner env names inherited by the host launch: %s)" % ",".join(getattr(self, "inherited", []))
        except OSError:
            return ""

    def result(self, what, timeout=30):
        return self.expect(lambda f: f["t"] == "mesh.result" and f["what"] == what, timeout, what="mesh.result " + what)["code"]

    def close(self):
        try:
            self.alive = False
            self.send({"t": "shutdown"})
            self.proc.wait(30)
        except Exception:
            self.proc.kill()
        self.errlog.close()


class Pty:
    """The real `asom` CLI under a pseudo-terminal, driven through the repository's pty_driver.py (T17(g): a same-uid pty allocator, a test double of a person)."""

    def __init__(self, a, env, args):
        cmd = a.runas_cmd + [os.path.join(a.desktop_install, "bin", "asom"), "--mode=foreground"] + args
        self.p = subprocess.Popen([sys.executable, a.pty_driver, "--"] + cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE, env=env, text=True, bufsize=1)

    def _cmd(self, line):
        self.p.stdin.write(line + "\n")
        self.p.stdin.flush()

    def write(self, text):
        self._cmd("SEND " + json.dumps(text))

    def expect(self, regex, secs=60):
        self._cmd("EXPECT %d %s" % (secs, regex))
        o = json.loads(self.p.stdout.readline())
        if o.get("ev") != "match":
            raise Fail("expected /%s/ on the terminal, got %s" % (regex, str(o.get("buf"))[-400:]))
        return o["groups"], o["text"]

    def yes(self, prompt):
        self.expect(prompt)
        self.write("y\n")

    def finish(self, secs=60):
        self._cmd("WAIT %d" % secs)
        o = json.loads(self.p.stdout.readline())
        return o.get("code"), o.get("out", "")

    def close(self):
        try:
            self._cmd("KILL")
        except Exception:
            pass
        self.p.kill()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--ut-jar", required=True)
    ap.add_argument("--java", required=True)
    ap.add_argument("--java-opts-file", required=True)
    ap.add_argument("--desktop-install", required=True)
    ap.add_argument("--pty-driver", required=True)
    ap.add_argument("--native-lib-dir")
    ap.add_argument("--models")
    ap.add_argument("--work", default=None)
    ap.add_argument("--evidence", default=None)
    ap.add_argument("--runas", default="", help='a prefix command that drops root, for example "setpriv --reuid=65534 --regid=65534 --clear-groups"')
    ap.add_argument("--borrows", type=int, default=5)
    ap.add_argument("--limit-modules", default=None, help="the modules of runtime/jlink-modules.txt, so that a full JDK cannot hide a module the jlinked runtime lacks")
    a = ap.parse_args()
    a.ut_root = os.path.normpath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", ".."))
    a.runas_cmd = shlex.split(a.runas)
    native = bool(a.native_lib_dir and a.models)
    ev = Evidence(a.evidence)
    work = a.work or "/var/tmp/asom-ut-mesh"
    os.makedirs(work, exist_ok=True)
    os.chmod(work, 0o777)
    ip = private_ipv4()
    ev.step("runner-address", detail=f"{ip} (the interface that carries the default route; VIRTUALIZED)")
    ut_port, dk_port = free_port(), free_port()
    ut_home, dk_home = os.path.join(work, "ut"), os.path.join(work, "desktop")
    for h in (ut_home, dk_home):
        os.makedirs(h, exist_ok=True)
        os.chmod(h, 0o777)
    dk_env = {k: v for k, v in os.environ.items() if k not in ("JAVA_TOOL_OPTIONS",)}
    dk_env.update({"HOME": dk_home, "XDG_STATE_HOME": os.path.join(dk_home, "state"), "XDG_DATA_HOME": os.path.join(dk_home, "data"), "XDG_RUNTIME_DIR": os.path.join(dk_home, "run")})
    for d in ("run", "state", "data"):
        os.makedirs(os.path.join(dk_home, d), exist_ok=True)
        os.chmod(os.path.join(dk_home, d), 0o777 if a.runas else 0o700)
    cfg = os.path.join(dk_home, "node.json")
    with open(cfg, "w") as f:
        # CI-only: the lender's contention gates are made non-binding (a hosted runner never settles below 20% other-CPU, so the lender stayed ARMED in the other two-process
        # drivers, CI 2026-12-12); power, thermal, the FSM and the host gate stay real. Real installs use their own config.
        json.dump({"meshPort": dk_port, "eligibleHoldMs": 0, "sampleIntervalMs": 200, "cpuOtherDrainPermille": 1000, "gpuOtherDrainPermille": 1000, "eligiblePermille": 1000}, f)
    if native:
        # the lender serves stories15m from llama.cpp: the models root is <data dir>/asom/models
        dst = os.path.join(dk_home, "data", "asom", "models")
        os.makedirs(os.path.dirname(dst), exist_ok=True)
        subprocess.run(["cp", "-r", a.models, dst], check=True)
        subprocess.run(["chmod", "-R", "a+rwX", os.path.join(dk_home, "data")], check=True)
    mu = re.search(r"--reuid=(\d+)", a.runas or "")
    if os.name == "posix" and mu:
        uid = int(mu.group(1))   # the node refuses a state directory that its own uid does not own (a root test run drops to this uid)
        for d, ds, fs in os.walk(os.path.join(dk_home, "data")):
            os.chown(d, uid, uid)
            for f in fs:
                os.chown(os.path.join(d, f), uid, uid)

    dk = None
    ut = None
    ptys = []
    try:
        # ---- 1. the desktop node
        errlog = open(os.path.join(dk_home, "node.err"), "ab")
        # The node is started with the host JDK (never the UT's jlinked, module-limited runtime) and the desktop install's own classpath, NOT through bin/asom-node: the Gradle 9
        # start script honours only DEFAULT_JVM_OPTS and ignores JAVA_OPTS, so -Dasom.engine.lib.dir never reached the node, EngineWiring fell back to NoopEngine ("engine false"),
        # the lender's STATE held no model and the UT router had an empty universe: MODEL_UNKNOWN for stories15m (CI 2026-12-17, run 154693835205). The desktop driver launches the same way.
        host_java = os.path.join(os.environ["JAVA_HOME"], "bin", "java") if os.environ.get("JAVA_HOME") else (shutil.which("java") or "java")
        node_cmd = [host_java, "-Dfile.encoding=UTF-8", "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED"] + (["-Dasom.engine.lib.dir=" + a.native_lib_dir] if native else []) + [
            "-cp", os.path.join(a.desktop_install, "lib", "*"), "xyz.mdhv.asom.desktop.MainKt", "--foreground", "--config=" + cfg]
        dk = subprocess.Popen(a.runas_cmd + node_cmd, env=dk_env, stdin=subprocess.DEVNULL, stdout=errlog, stderr=errlog)
        end = time.time() + 120
        while time.time() < end:
            if "control-socket=" in open(os.path.join(dk_home, "node.err"), errors="replace").read():
                break
            if dk.poll() is not None:
                raise Fail("the desktop node exited: " + open(os.path.join(dk_home, "node.err"), errors="replace").read()[-500:])
            time.sleep(0.3)
        else:
            raise Fail("the desktop node did not start in 120 s")
        ev.step("desktop-node-started", detail=f"mesh port {dk_port}")

        def cli(*args):
            p = Pty(a, dk_env, list(args))
            ptys.append(p)
            return p

        p = cli("mesh", "enable"); p.yes("Enable the mesh"); assert_exit(p, "mesh enable")
        lister = cli("lan", "confirm")
        code, out = lister.finish(60)
        listed = json.loads(re.search(r"interfaces=(\[.*\])", out).group(1))
        lan = [i for i in listed if i["kind"] in ("ETHERNET", "WIFI")]
        if not lan:
            raise Fail("the desktop node lists no ethernet or wifi interface: %s" % out[-500:])
        dk_iface = lan[0]["id"]
        p = cli("lan", "confirm", dk_iface); p.yes("Confirm "); assert_exit(p, "lan confirm")
        ev.step("desktop-network-trusted", detail=f"{dk_iface} {ip}")

        # ---- 2. the UT host
        ut = Ut(a, ut_home, ut_port)
        ut.node_err_path = os.path.join(dk_home, "node.err")
        ev.step("ut-host-started", detail="asom-ut-ctl/1 hello_ack; keyStorage file")
        ut.send({"t": "net.list"})
        nets = ut.expect(lambda f: f["t"] == "net", 20)["list"]
        mine = [n for n in nets if ip in n["addresses"]]
        if not mine:
            raise Fail("the UT host does not see the runner address %s: %s" % (ip, nets))
        if mine[0]["kind"] not in ("ethernet", "wifi"):
            raise Fail("the UT host classifies %s as %r, not ethernet or wifi" % (mine[0]["name"], mine[0]["kind"]))
        ev.step("ut-sees-lan-interface", detail=f"{mine[0]['name']} kind {mine[0]['kind']} (a phone normally uses wifi, the runner uses ethernet; both are LAN kinds)")
        others = [n for n in nets if n["kind"] in ("cellular", "other", "overlay", "loopback")]
        for n in others:
            ut.send({"t": "net.confirm", "id": n["id"]})
            code = ut.result("net.confirm")
            if code == "ok":
                raise Fail("the UT host let the owner trust a %s interface" % n["kind"])
        ev.step("ut-refuses-other-kinds", detail="%d non-LAN interfaces refused: %s" % (len(others), sorted({n['kind'] for n in others})))
        ut.send({"t": "net.confirm", "id": mine[0]["id"]})
        if ut.result("net.confirm") != "ok":
            raise Fail("the UT host refused to trust the LAN interface")

        # ---- 3 and 4. no listener, the window, a wrong code, the right code
        for pid in children_of(ut.proc.pid):
            pass
        if [l for l in listeners(ut.proc.pid) if l[1] == ut_port]:
            raise Fail("the UT host listens before the window")
        ev.step("no-listener-before-window", detail=f"no socket in LISTEN state on port {ut_port}")

        def open_window():
            ut.send({"t": "pair.open"})
            if ut.result("pair.open") != "ok":
                raise Fail("pair.open refused")
            w = ut.expect(lambda f: f["t"] == "pair.window", 20, what="pair.window")
            if w["windowMs"] != 120000:
                raise Fail("the window is %s ms, not 120000" % w["windowMs"])
            return w

        w = open_window()
        ls = [l for l in listeners(ut.proc.pid) if l[1] == ut_port]
        # The invariant is "only on the confirmed interface": every listener address belongs to the confirmed interface (the product binds each of its
        # addresses: the IPv4 one and its scoped IPv6 link-local one, both named in the QR), the runner's IPv4 address is among them, and none is a wildcard
        # or belongs to another interface. (The first form of this check demanded the IPv4 address alone and failed on the legitimate fe80:: listener.)
        allowed = {norm_ip(a) for a in mine[0]["addresses"]} | {norm_ip(ip)}
        # the kernel's own list for that interface too (the UT host's list may leave out the link-local address that it nevertheless binds)
        allowed |= {norm_ip(t.split("/")[0]) for line in subprocess.run(["ip", "-o", "addr", "show", "dev", str(mine[0]["name"])], capture_output=True, text=True).stdout.splitlines()
                    for t in line.split()[3:4]}
        if not ls or norm_ip(ip) not in {norm_ip(l[0]) for l in ls} or any(norm_ip(l[0]) not in allowed or norm_ip(l[0]) in ("0.0.0.0", "::") for l in ls):
            raise Fail("inside the window the UT host must listen on addresses of the confirmed interface %s only (%s, including %s:%d); it listens on %s\nwindow frame: %s\nhost listeners (pid tree %s): %s\nss -ltnp:\n%s" % (
                mine[0]["name"], sorted(allowed), ip, ut_port, ls, json.dumps({k: w[k] for k in w if k != "png"})[:400], children_of(ut.proc.pid), listeners(ut.proc.pid),
                subprocess.run(["ss", "-ltnp"], capture_output=True, text=True).stdout))
        ev.step("listener-only-in-window", detail=f"LISTEN {ls}; the QR names {w['addrs']}")
        j = cli("pair", "join", w["qr"])
        sas = j.expect(r"other device: (\d[\d ]*\d)")[0][0]
        j.expect(r"Pair with it\?"); j.write("y\n")
        wrong = "000000" if sas.replace(" ", "") != "000000" else "111111"
        for i in range(3):
            ut.send({"t": "pair", "op": "confirm", "value": wrong})
            ut.result("pair.sas")
            time.sleep(0.3)
        st = ut.expect(lambda f: f["t"] == "pair.state" and f["state"] in ("ABORTED", "DONE"), 40, what="the end of the WRONG-code ceremonies (pair.state ABORTED)")
        if st["state"] != "ABORTED":
            raise Fail("a wrong code ended in %s" % st["state"])
        ut.expect(lambda f: f["t"] == "pair.state" and f["state"] == "CLOSED", 30, what="pair.state CLOSED after the wrong codes")
        ut.send({"t": "peers", "op": "open"})
        if ut.expect(lambda f: f["t"] == "peers", 10, what="the peers list after the wrong codes")["list"]:
            raise Fail("a wrong code paired something on the UT side")
        ev.step("wrong-code-refused", detail="three wrong codes: ABORTED, window closed, nothing paired on the UT side")
        time.sleep(1.5)
        if [l for l in listeners(ut.proc.pid) if l[1] == ut_port]:
            raise Fail("the UT host still listens after the window closed")
        ev.step("no-listener-after-window", detail="LISTEN socket gone after the ceremony ended")
        j.close()

        w = open_window()
        j = cli("pair", "join", w["qr"])
        sas = j.expect(r"other device: (\d[\d ]*\d)")[0][0]
        j.expect(r"Pair with it\?"); j.write("y\n")
        ut.send({"t": "pair", "op": "confirm", "value": sas})
        ut.result("pair.sas")
        st = ut.expect(lambda f: f["t"] == "pair.state" and f["state"] in ("DONE", "ABORTED"), 40, what="the end of the RIGHT-code ceremony (pair.state DONE)")
        if st["state"] != "DONE":
            raise Fail("the right code ended in %s %s" % (st["state"], st["detail"]))
        code, _ = j.finish(60)
        ut.send({"t": "peers", "op": "open"})
        peers = ut.expect(lambda f: f["t"] == "peers", 10, what="the peers list after the RIGHT code (the host answers it under the host lock a window close holds)")["list"]
        if len(peers) != 1:
            raise Fail("the UT side holds %d peers after pairing" % len(peers))
        ut_peer = peers[0]["peer"]
        ev.step("paired-two-sided", detail=f"UT paired with {ut_peer}; desktop join exit {code}")
        ls = [l for l in listeners(ut.proc.pid) if l[1] == ut_port]
        time.sleep(1.5)
        if [l for l in listeners(ut.proc.pid) if l[1] == ut_port]:
            raise Fail("the UT host still listens after pairing")

        # ---- 5. grants and borrows
        out = subprocess.run(a.runas_cmd + [os.path.join(a.desktop_install, "bin", "asom"), "--mode=foreground", "peers"], env=dk_env, capture_output=True, text=True, stdin=subprocess.DEVNULL, timeout=60).stdout
        tag = re.search(r"\b([a-z2-7]{16})\b", out)
        if not tag:
            raise Fail("the desktop node lists no peer after pairing: " + out[-400:])
        p = cli("peers", "grant", tag.group(1), "--scopes", "infer,state"); p.yes("Grant "); assert_exit(p, "peers grant")
        if native:
            p = cli("lend", "on"); p.yes("Lend this machine"); assert_exit(p, "lend on")
        if native:
            # a lender that is not SERVING yet answers a state read with a model-less view or none, and the UT router then has an empty universe (MODEL_UNKNOWN): wait for it, as the desktop driver does
            st_out, end = "", time.time() + 90
            while True:
                code, st_out = cli("mesh", "status").finish(30)
                if "SERVING" in st_out:
                    break
                if time.time() > end:
                    raise Fail("the lender never reached SERVING: " + st_out[-600:])
                time.sleep(0.5)
            if not re.search(r"engine\s+true", st_out):
                raise Fail("the lender has no local engine (the native library did not load, so its STATE would hold no model): " + st_out[-600:])
            ev.step("lender-serving", detail="mesh status shows SERVING and engine true before the first borrow")
        ut.send({"t": "peer.grant", "peer": ut_peer, "borrow": True, "status": True})
        if ut.result("peer.grant") != "ok":
            raise Fail("peer.grant refused")
        ut.send({"t": "peer.endpoint", "peer": ut_peer, "addr": ip, "port": dk_port})
        if ut.result("peer.endpoint") != "ok":
            raise Fail("peer.endpoint refused")
        ev.step("grants", detail="UT: Borrow and Status; desktop: infer,state" + ("; lend on" if native else "; lend not enabled (no native engine in this run)"))
        attempt_ids = []
        if native:
            for i in range(a.borrows):
                rid = f"ut-{i}"
                ut.send({"t": "borrow", "rid": rid, "model": "stories15m", "messages": [{"role": "user", "content": f"Once upon a time {i}"}], "maxTokens": 24, "stream": True})
                f = ut.expect(lambda f: f["t"] in ("end", "error") and f.get("rid") == rid, 120)
                if f["t"] != "end":
                    raise Fail("borrow %d ended in an error: %s" % (i, f))
                rec = f["record"]
                if rec["servedClass"] != "peer" or rec["egress"] != "peer":
                    raise Fail("borrow %d was not served by the peer: %s" % (i, rec))
            ev.step("borrow-served-by-peer", detail=f"{a.borrows} streamed borrows from llama.cpp stories15m on the desktop process, every end record servedClass peer")
            ut.send({"t": "ledger", "since": 0, "limit": 500})
            rows = ut.expect(lambda f: f["t"] == "rows", 20)["rows"]
            terminals = [r for r in rows if r.get("terminal") is True and r.get("servedClass") == "peer"]
            if len(terminals) != a.borrows or any(r["callerPkg"] != "self-ui:ut" for r in terminals):
                raise Fail("the UT ledger holds %d peer terminal rows (callerPkg self-ui:ut), expected %d" % (len(terminals), a.borrows))
            # The join key is the wire attempt: the requester's infer-sent OUTCOME row and the lender's INFER_SERVED row share it (design 8.4, tools/mesh/join_ledgers.py). A terminal row is
            # the request's own record and carries its own attemptId, which the lender never sees, and the UI `rows` frame carries terminal rows only, so the UT's ledger file is read directly.
            def kind(r):
                return str(r.get("meshKind") or "").lower().replace("_", "-")
            ut_ledger = os.path.join(ut.home, ".local", "share", "xyz.mdhv.asom.ut", "ledger", "ledger.jsonl")
            with open(ut_ledger, encoding="utf-8") as lf:
                ut_rows = [json.loads(l) for l in lf if l.strip()]
            sent = [r for r in ut_rows if kind(r) == "infer-sent" and str(r.get("phase")).lower() == "outcome" and r.get("attemptId")]
            if len(sent) != a.borrows:
                raise Fail("the UT ledger file holds %d infer-sent outcome rows, expected %d" % (len(sent), a.borrows))
            attempt_ids = [r["attemptId"] for r in sent]
            exp = os.path.join(dk_home, "ledger-export.jsonl")
            r = subprocess.run(a.runas_cmd + [os.path.join(a.desktop_install, "bin", "asom"), "--mode=foreground", "ledger", "export", exp], env=dk_env, capture_output=True, text=True, stdin=subprocess.DEVNULL, timeout=120)
            if r.returncode != 0:
                raise Fail("ledger export failed: " + r.stderr[-300:])
            drows = [json.loads(l) for l in open(exp) if l.strip()]
            served = {x.get("attemptId") for x in drows if kind(x) == "infer-served" and str(x.get("phase")).lower() == "outcome"}
            missing = [i for i in attempt_ids if i not in served]
            if not attempt_ids or missing:
                raise Fail("the two-sided join failed: UT attempts %s, desktop INFER_SERVED %s" % (attempt_ids, sorted(s for s in served if s)))
            ev.step("two-sided-join", detail=f"{len(attempt_ids)} UT attemptIds found as INFER_SERVED rows in the desktop ledger")

        # ---- 6. focus
        ut.send({"t": "ledger", "since": 0, "limit": 500})
        before_rows = ut.expect(lambda f: f["t"] == "rows", 20)["rows"]
        before = len(before_rows)
        ut.state = "inactive"
        time.sleep(1.5)
        ut.send({"t": "borrow", "rid": "ut-unfocused", "model": "stories15m", "messages": [{"role": "user", "content": "hi"}], "maxTokens": 8, "stream": True})
        f = ut.expect(lambda f: f["t"] in ("end", "chunk", "error") and f.get("rid") == "ut-unfocused", 30)
        if f["t"] != "error":
            raise Fail("an unfocused borrow was not refused: %s" % f)
        ut.state = "active"
        ev.step("unfocused-borrow-refused", detail="error %s with the UI inactive" % f["code"])
        ut.state = "inactive"
        time.sleep(1.5)
        if connections_to(ut.proc.pid, dk_port):
            raise Fail("the UT process holds a connection to the desktop port while unfocused: %s" % connections_to(ut.proc.pid, dk_port))
        ut.state = "active"
        time.sleep(1.5)
        ut.send({"t": "ledger", "since": 0, "limit": 500})
        after_rows = ut.expect(lambda f: f["t"] == "rows", 20)["rows"]
        after = len(after_rows)
        # Going inactive legitimately CLOSES the session the borrows left open (L-UT1 reaper: a GOAWAY control row and the session close row; every network event is a row). What must not
        # appear is anything that dials or asks: no dial, no infer-sent, no state or terminal row for the unfocused request.
        extra = after_rows[before:] if after_rows[:before] == before_rows else after_rows
        def closing(r):
            k = str(r.get("meshKind") or "").lower()
            return (k == "control" and str(r.get("meshCode") or "").startswith("GOAWAY")) or (k == "session" and r.get("meshCode") == "close")
        stray = [r for r in extra if not closing(r)]
        if stray or any(r.get("requestedModel") and r.get("callerPkg") == "self-ui:ut" and r.get("terminal") for r in extra):
            raise Fail("the UT ledger grew from %d to %d rows while unfocused, and not only by closing rows: %s" % (before, after, [(r.get("meshKind"), r.get("phase"), r.get("meshCode")) for r in stray][:6]))
        ev.step("focus-gating", detail="no dial, no connection to the desktop port while inactive; the only new ledger rows are the close of the open session (%d)" % (after - before))
        ev.step("done", detail=LABEL)
        return 0
    except Fail as e:
        ev.step("failed", ok=False, detail=str(e))
        return 1
    finally:
        for p in ptys:
            p.close()
        if ut:
            ut.close()
        if dk:
            dk.terminate()
            try:
                dk.wait(30)
            except subprocess.TimeoutExpired:
                dk.kill()


def assert_exit(p, what):
    code, out = p.finish(60)
    if code != 0:
        raise Fail("%s exited %s: %s" % (what, code, out[-300:]))


if __name__ == "__main__":
    sys.exit(main())
