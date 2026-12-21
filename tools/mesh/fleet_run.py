#!/usr/bin/env python3
"""The linux-fleet scenario: five REAL asom nodes in Docker on an internal bridge. Standard library only; run it as `python3 -I`.

    fleet_run.py images --work <dir> --pkgs <dir with the .deb and the .tar.gz> --kit <fleetkit dir> --loadgen <asom-loadgen dir> --engine <native stage dir> --models <ModelLayout root>
    fleet_run.py run    --out <dir> [--load-seconds 600] [--idle-seconds 180] [--chaos 0.3,0.5,0.6,0.8]
    fleet_run.py down

VIRTUALIZED - NOT DEVICE EVIDENCE. Test-only mechanisms are labelled where they appear: the fleet kit (frame tap, appended to the installed class path by run-node.sh, ASOM_TESTKIT=1),
the scripted slow lender E. Real keys are never used: the key typed into A is a generated dummy.

What the run does (docs/s3/FLEET.md has the proof table):
  images  one image per node, each from a digest-pinned base (A debian:13 + `apt-get install -y ./asom-desktop_*.deb`, B archlinux:base + tarball, C and D ubuntu:24.04 + tarball, E ubuntu:24.04 + tarball
          + the scripted slow lender). D's CPU quota is 1, so its engine has one thread. The staged llama.cpp build and the models are copied in.
  run     `docker network create --internal --ipv6=false --subnet 172.30.0.0/24 asomfleet` (no outside egress, no default route: the core `no-gw` fingerprint applies for the whole run),
          every node started by run-node.sh, then THROUGH THE REAL CLI UNDER A PTY (docker exec -it: the tty handoff is what is exercised): mesh enable, lan confirm eth0, full-mesh pairing A-D plus A-E
          with a typed SAS (one wrong code refused first), grants, manifest share, lending on B-E, a dummy key on A, the advisor on A, MeshTrace on A and B, three cloud requests on A and one on B against
          the TEST ONLY mock provider container (172.30.0.30, only A has its URL); then asom-loadgen on A and B at once,
          chaos on a clock (kill C, restart C, change B's address, revoke D on A), an idle window, and the collection of every export, log and tap into <out>. A tcpdump on the bridge
          (BPF `ip and (tcp or udp)`) runs for the whole time; ARP, IPv6 ND/MLD and IGMP are outside that filter, and IPv6 is off on the network.
The assertions are tools/mesh/fleet_assert.py's, over <out>.
"""
import argparse
import json
import os
import pty
import re
import shutil
import signal
import subprocess
import sys
import threading
import time

NET = "asomfleet"
SUBNET = "172.30.0.0/24"
MESH_PORT = 11436
BASES = {
    # resolved from the Docker Hub registry API on 2026-12-10 (multi-arch index digests); the workflow header records the same values
    "debian": "debian:13@sha256:3cda3ca472ce45507a5109c6a3907093e24d9ae67d55954c9a07a45665dafba2",
    "arch": "archlinux:base@sha256:7ce4d7b3fadf988721f261c0905557907eaa30f6edc3ada279b0515cdfe567bc",
    "ubuntu": "ubuntu:24.04@sha256:168a88cc61bdd95c8f871e3903d4e0a525e340c2b28a70dadd6d1503ecc7c391",
}
NODES = {
    "A": {"base": "debian", "install": "deb", "ip": "172.30.0.11", "cpus": "2", "flags": "", "engine": "native", "what": "debian:13 + apt-get install of the .deb; holds only the advisor model, so it must place every request"},
    "B": {"base": "arch", "install": "tar", "ip": "172.30.0.12", "cpus": "2", "flags": "", "engine": "native", "what": "archlinux:base + tarball"},
    "C": {"base": "ubuntu", "install": "tar", "ip": "172.30.0.13", "cpus": "2", "flags": "", "engine": "native", "what": "ubuntu:24.04 + tarball"},
    "D": {"base": "ubuntu", "install": "tar", "ip": "172.30.0.14", "cpus": "1", "flags": "", "engine": "native", "what": "ubuntu:24.04 + tarball, one CPU so one engine thread"},
    "E": {"base": "ubuntu", "install": "tar", "ip": "172.30.0.15", "cpus": "1", "flags": "--scripted-lender --decode-tps 2 --ttft-ms 4000", "engine": "none", "what": "testkit slow lender (labelled): scripted engine, 2 tok/s, 4 s to first token"},
}
B_NEW_IP = "172.30.0.22"
# TEST ONLY: the mock OpenAI-compatible provider (tools/mesh/fleet/mock_provider.py), one more container on the internal network; ONLY node A is given its URL (ASOM_TEST_PROVIDER_URLS,
# honoured by the node only with ASOM_TESTKIT=1 and the loopback sentinel, and only for a literal address of this network). The provider id is the vault key name A's dummy key is stored under.
MOCK = {"name": "asom-fleet-mock", "image": "asomfleet-mock:ci", "ip": "172.30.0.30", "port": 8080, "provider": "openrouter", "model": "llama-3.3-70b"}
LABEL = "VIRTUALIZED - NOT DEVICE EVIDENCE"
DUMMY_KEY = "sk-fleet-DUMMY-" + "".join(chr(97 + (b % 26)) for b in os.urandom(14)) + "-" + str(int(time.time()))
VAULT_PASS = "fleet vault passphrase " + str(int.from_bytes(os.urandom(3), "big"))


def ctr(n):
    return "asom-fleet-" + n.lower()


def sh(argv, check=True, capture=True, timeout=None, input=None):
    r = subprocess.run(argv, check=False, capture_output=capture, text=True, timeout=timeout, input=input)
    if check and r.returncode != 0:
        raise RuntimeError(f"{' '.join(argv)[:200]} -> exit {r.returncode}: {((r.stderr or r.stdout or '')[-600:])}")
    return r


def say(msg):
    print(f"{time.strftime('%H:%M:%S')} {msg}", flush=True)


# ---------------------------------------------------------------------------------------------------------------------------------- stall diagnostics
# Hosted fleet run 50791826804 hung: every request on A, B, C, D and E took 20 s or more, a `docker kill` found the container's main process a zombie, and the run only ended when a
# 1200 s wait expired, with no verdicts and nothing that said where the nodes were stuck. What a stuck node needs to show is its threads (what each waits on), the kernel's view of those
# threads (a thread in state D waits for the disk, not for a lock) and the host's pressure (io, cpu, memory). Thread dumps hold stack frames only: no request, row, key or payload.
DIAG = {"dir": None}
_DIAG_LOCK = threading.Lock()
_DIAG_DONE = set()
JVM_FINDER = "for p in /proc/[0-9]*; do if grep -qa FleetNodeLaunche[r] $p/cmdline 2>/dev/null; then echo ${p#/proc/}; break; fi; done"


def host_diag(label):
    """The host's own view at a stall: load, pressure stall information (io, cpu, memory), disk, containers' CPU and memory, and every process in uninterruptible sleep (state D)."""
    d = DIAG["dir"]
    if not d:
        return
    os.makedirs(d, exist_ok=True)
    cmds = [
        ["sh", "-c", "date -u +%FT%TZ; cat /proc/loadavg; for f in cpu io memory; do echo \"-- pressure $f\"; cat /proc/pressure/$f 2>&1; done; echo '-- meminfo'; head -n 6 /proc/meminfo; echo '-- df'; df -h / /tmp 2>&1; echo '-- state D'; ps -eo pid,stat,wchan:28,etime,comm 2>&1 | awk 'NR==1 || $2 ~ /^D/'"],
        ["docker", "stats", "--no-stream", "--format", "{{.Name}} cpu={{.CPUPerc}} mem={{.MemUsage}} blk={{.BlockIO}} pids={{.PIDs}}"],
    ]
    text = ""
    for c in cmds:
        try:
            r = subprocess.run(c, capture_output=True, text=True, timeout=60)
            text += (r.stdout or "") + (r.stderr or "")
        except Exception as e:  # a diagnostic never fails the run
            text += f"{c[0]}: {e}\n"
    with open(os.path.join(d, f"host-{label}.txt"), "w") as f:
        f.write(text)


def thread_dump(n, label):
    """What node [n]'s JVM threads are doing: its `jcmd Thread.print` when the runtime ships one, else SIGQUIT (the JVM prints the dump to its stdout, which is the node.out log), plus every
    task's kernel state and wait channel. Written to diag/threads-<node>-<label>.txt; never raises."""
    d = DIAG["dir"]
    if not d:
        return
    try:
        os.makedirs(d, exist_ok=True)
        c = ctr(n)
        pid = (sh(["docker", "exec", "-u", "root", c, "sh", "-c", JVM_FINDER], check=False, timeout=30).stdout or "").strip()
        text = f"node {n} container {c} jvm pid {pid or 'NOT FOUND'}\n"
        if pid:
            before = (sh(["docker", "exec", "-u", "root", c, "sh", "-c", "wc -c < /home/fleet/logs/node.out"], check=False, timeout=30).stdout or "0").strip() or "0"
            jc = sh(["docker", "exec", "-u", "fleet", c, "sh", "-c", f"if [ -x /opt/asom/current/lib/runtime/bin/jcmd ]; then /opt/asom/current/lib/runtime/bin/jcmd {pid} Thread.print; else exit 127; fi"], check=False, timeout=90)
            if jc.returncode == 0 and jc.stdout.strip():
                text += "-- jcmd Thread.print\n" + jc.stdout
            else:
                sh(["docker", "exec", "-u", "root", c, "kill", "-QUIT", pid], check=False, timeout=30)
                time.sleep(3)
                dump = sh(["docker", "exec", "-u", "root", c, "sh", "-c", f"tail -c +{int(before) + 1} /home/fleet/logs/node.out | head -c 400000"], check=False, timeout=60)
                text += "-- SIGQUIT dump from node.out\n" + (dump.stdout or dump.stderr or "")
            st = sh(["docker", "exec", "-u", "root", c, "sh", "-c",
                     f"echo '-- kernel state and wait channel per task (D = waiting for the disk)'; for t in /proc/{pid}/task/*; do echo \"$(cat $t/comm) $(awk '/^State/{{print $2}}' $t/status) $(cat $t/wchan 2>/dev/null)\"; done | sort | uniq -c | sort -rn | head -n 60"], check=False, timeout=60)
            text += st.stdout or st.stderr or ""
        with open(os.path.join(d, f"threads-{n}-{label}.txt"), "w") as f:
            f.write(text)
    except Exception as e:
        say(f"thread dump of {n} ({label}) failed: {e}")


def diag_all(label, once=True):
    """Host view plus a thread dump of every node, in parallel, bounded. [once]: a label is dumped at most once per run (the first stall is the evidence; a dozen echoes are noise)."""
    with _DIAG_LOCK:
        if once and label in _DIAG_DONE:
            return
        _DIAG_DONE.add(label)
    say(f"stall diagnostics '{label}': host view and thread dumps of every node into {DIAG['dir']}")
    ts = [threading.Thread(target=host_diag, args=(label,))] + [threading.Thread(target=thread_dump, args=(n, label)) for n in NODES]
    for t in ts:
        t.start()
    for t in ts:
        t.join(180)


# ---------------------------------------------------------------------------------------------------------------------------------- images
def link_tree(src, dst):
    shutil.copytree(src, dst, copy_function=lambda s, d, **kw: (os.link(s, d) if _same_dev(s, d) else shutil.copy2(s, d)), dirs_exist_ok=True)


def _same_dev(s, d):
    try:
        return os.stat(s).st_dev == os.stat(os.path.dirname(d)).st_dev
    except OSError:
        return False


def pull_with_retry(ref, tries=8):
    """A registry may answer 429 to an anonymous pull; the bases are pulled first, with a back-off, so that the builds find them local."""
    for i in range(tries):
        r = sh(["docker", "pull", "-q", ref], check=False)
        if r.returncode == 0:
            return
        say(f"pull {ref[:40]} failed ({(r.stderr or '').strip()[-120:]}); retry {i + 1}/{tries} in {20 * (i + 1)} s")
        time.sleep(20 * (i + 1))
    raise RuntimeError(f"could not pull {ref}")


def cmd_images(a):
    here = os.path.dirname(os.path.abspath(__file__))
    out = {}
    for ref in sorted(set(BASES[s["base"]] for s in NODES.values())):
        pull_with_retry(ref)
    for n, spec in NODES.items():
        ctx = os.path.join(a.work, "ctx-" + n.lower())
        shutil.rmtree(ctx, ignore_errors=True)
        os.makedirs(os.path.join(ctx, "pkg"))
        pkgs = [f for f in os.listdir(a.pkgs) if (spec["install"] == "deb" and f.endswith(".deb")) or (spec["install"] == "tar" and f.endswith(".tar.gz"))]
        if len(pkgs) != 1:
            sys.exit(f"{n}: expected exactly one {spec['install']} package in {a.pkgs}, found {pkgs}")
        for f in pkgs:
            (os.link if _same_dev(os.path.join(a.pkgs, f), os.path.join(ctx, "pkg", f)) else shutil.copy2)(os.path.join(a.pkgs, f), os.path.join(ctx, "pkg", f))
        link_tree(os.path.join(a.kit, "lib"), os.path.join(ctx, "kit", "lib"))
        link_tree(a.loadgen, os.path.join(ctx, "loadgen"))
        os.makedirs(os.path.join(ctx, "engine"))
        if spec["engine"] == "native" and a.engine:
            link_tree(a.engine, os.path.join(ctx, "engine"))
        os.makedirs(os.path.join(ctx, "models"))
        if spec["engine"] == "native" and a.models:
            # A holds ONLY the advisor's model: it cannot serve stories15m itself, so every request of A's load must be placed on a peer (B, C, D or E), which is what makes the spread, the
            # kick, the failover and the revoke measurable. (A first run in which every node held stories15m was answered 92% by the requesters' own engines.)
            if n != "A":
                link_tree(os.path.join(a.models, "stories15m"), os.path.join(ctx, "models", "stories15m"))
            elif os.path.isdir(os.path.join(a.models, "smollm2-360m-instruct-q8")):
                link_tree(os.path.join(a.models, "smollm2-360m-instruct-q8"), os.path.join(ctx, "models", "smollm2-360m-instruct-q8"))
        shutil.copy2(os.path.join(here, "fleet", "Dockerfile"), ctx)
        shutil.copy2(os.path.join(here, "fleet", "run-node.sh"), ctx)
        argv = ["docker", "build", "-t", f"asomfleet-{n.lower()}:ci", "--build-arg", f"BASE={BASES[spec['base']]}", "--build-arg", f"INSTALL={spec['install']}"]
        for kv in a.build_arg:
            argv += ["--build-arg", kv]
        if a.build_network:
            argv += ["--network", a.build_network]
        say(f"image {n}: {spec['what']}")
        sh(argv + [ctx], capture=False)
        shutil.rmtree(ctx, ignore_errors=True)  # a build context is hard links or copies of every jar and model: do not keep five of them on a runner's disk
        iid = sh(["docker", "image", "inspect", "-f", "{{.Id}}", f"asomfleet-{n.lower()}:ci"]).stdout.strip()
        out[n] = {"image": f"asomfleet-{n.lower()}:ci", "id": iid, "base": BASES[spec["base"]], "install": spec["install"], "what": spec["what"]}
    # the mock provider's image (TEST ONLY): the ubuntu base plus python3, the stdlib mock, no asom code
    mctx = os.path.join(a.work, "ctx-mock")
    shutil.rmtree(mctx, ignore_errors=True)
    os.makedirs(mctx)
    shutil.copy2(os.path.join(here, "fleet", "Dockerfile.mock"), os.path.join(mctx, "Dockerfile"))
    shutil.copy2(os.path.join(here, "fleet", "mock_provider.py"), mctx)
    margv = ["docker", "build", "-t", MOCK["image"], "--build-arg", f"BASE={BASES['ubuntu']}"]
    if a.build_network:
        margv += ["--network", a.build_network]
    say("image mock: the TEST ONLY mock OpenAI-compatible provider (ubuntu + python3)")
    sh(margv + [mctx], capture=False)
    shutil.rmtree(mctx, ignore_errors=True)
    out["mock"] = {"image": MOCK["image"], "id": sh(["docker", "image", "inspect", "-f", "{{.Id}}", MOCK["image"]]).stdout.strip(), "base": BASES["ubuntu"], "what": "TEST ONLY mock provider"}
    os.makedirs(a.work, exist_ok=True)
    with open(os.path.join(a.work, "images.json"), "w") as f:
        json.dump(out, f, indent=1)
    say("images built: " + ", ".join(f"{n}={v['id'][:19]}" for n, v in out.items()))
    return 0


# ---------------------------------------------------------------------------------------------------------------------------------- the CLI under a pty
ANSI = re.compile(r"\x1b\[[0-9;?]*[ -/]*[@-~]|\x1b[()][A-Z0-9]|\r")


class Session:
    """`docker exec -it -u fleet <node> <argv>` with its stdin, stdout and stderr on a pty OF OURS: the container sees a real terminal, so the tty handoff of the `asom` CLI is the real one."""

    def __init__(self, node, argv, transcript=None):
        self.node, self.argv = node, argv
        self.master, slave = pty.openpty()
        self.p = subprocess.Popen(["docker", "exec", "-it", "-u", "fleet", ctr(node)] + argv, stdin=slave, stdout=slave, stderr=slave, close_fds=True, start_new_session=True)
        os.close(slave)
        self.buf, self.pos, self.cond, self.eof = "", 0, threading.Condition(), False
        self.transcript = transcript
        threading.Thread(target=self._pump, daemon=True).start()

    def _pump(self):
        while True:
            try:
                data = os.read(self.master, 65536)
            except OSError:
                data = b""
            with self.cond:
                if not data:
                    self.eof = True
                    self.cond.notify_all()
                    return
                self.buf += ANSI.sub("", data.decode("utf-8", "replace"))
                self.cond.notify_all()

    def expect(self, pattern, timeout=60):
        rx, end = re.compile(pattern), time.time() + timeout
        with self.cond:
            while True:
                m = rx.search(self.buf, self.pos)
                if m:
                    self.pos = m.end()
                    return m
                if self.eof or self.p.poll() is not None:
                    # the process may have printed its last bytes just before exiting
                    m = rx.search(self.buf, self.pos)
                    if m:
                        self.pos = m.end()
                        return m
                    raise RuntimeError(f"{self.node}: `{' '.join(self.argv)[:60]}` ended while waiting for /{pattern}/; output tail: {self.buf[-500:]!r}")
                left = end - time.time()
                if left <= 0:
                    raise RuntimeError(f"{self.node}: timeout waiting for /{pattern}/ in `{' '.join(self.argv)[:60]}`; output tail: {self.buf[-500:]!r}")
                self.cond.wait(min(left, 0.5))

    def send(self, line):
        os.write(self.master, (line + "\n").encode())

    def finish(self, timeout=120):
        try:
            code = self.p.wait(timeout)
        except subprocess.TimeoutExpired:
            self.p.kill()
            raise RuntimeError(f"{self.node}: `{' '.join(self.argv)[:60]}` did not exit; output tail: {self.buf[-500:]!r}")
        time.sleep(0.2)
        try:
            os.close(self.master)
        except OSError:
            pass
        if self.transcript is not None:
            self.transcript.append({"node": self.node, "argv": self.argv, "exit": code, "output": self.buf})
        return code, self.buf


TRANSCRIPTS = []


def asom(node, *args, answer=None, prompt=None, timeout=120):
    """One `asom` verb on a node. With [answer] the verb's first prompt is answered. Returns (exit, output)."""
    s = Session(node, ["asom", *args], TRANSCRIPTS)
    if answer is not None:
        s.expect(prompt, 60)
        s.send(answer)
    return s.finish(timeout)


def asom_ok(node, *args, **kw):
    code, out = asom(node, *args, **kw)
    if code != 0:
        raise RuntimeError(f"{node}: asom {' '.join(args)} exited {code}: {out[-400:]}")
    return out


def plain(node, argv, check=True, timeout=120):
    """A docker exec WITHOUT a tty (a verb that is not trust-raising, or any tool)."""
    r = sh(["docker", "exec", "-u", "fleet", ctr(node)] + argv, check=check, timeout=timeout)
    return r


def node_json(node, *args):
    r = plain(node, ["asom", "--json", *args])
    return json.loads(r.stdout.strip().splitlines()[-1])


def pair(x, y, codes):
    """x shows, y joins. Returns (exit of x, exit of y)."""
    sx = Session(x, ["asom", "pair", "show"], TRANSCRIPTS)
    uri = sx.expect(r"(asom-pair:[^\s']+)", 60).group(1)
    sy = Session(y, ["asom", "pair", "join", uri], TRANSCRIPTS)
    sas = sy.expect(r"other device: (\d[\d ]*\d)", 60).group(1).replace(" ", "")
    sy.expect(r"Pair with it\?", 30)
    sy.send("y")
    for c in codes(sas):
        try:
            sx.expect(r"Type the code shown on the other device: ", 30)
        except RuntimeError:
            break
        sx.send(c)
    return sx.finish(180)[0], sy.finish(180)[0]


# ---------------------------------------------------------------------------------------------------------------------------------- the run
def wait_socket(n, timeout=120):
    """The node answers on its control socket. A socket FILE is not enough: a killed node leaves its file behind, and `asom` then says nothing is listening."""
    end = time.time() + timeout
    while time.time() < end:
        r = sh(["docker", "exec", "-u", "fleet", ctr(n), "asom", "--json", "mesh", "status"], check=False)
        if r.returncode == 0 and r.stdout.strip().startswith("{"):
            return
        time.sleep(1)
    raise RuntimeError(f"{n}: the node never answered on its control socket; node.err tail: {sh(['docker', 'exec', ctr(n), 'tail', '-n', '20', '/home/fleet/logs/node.err'], check=False).stdout[-800:]}")


def bridge_name():
    nid = sh(["docker", "network", "inspect", NET, "-f", "{{.Id}}"]).stdout.strip()
    return "br-" + nid[:12]


def now_ms():
    return int(time.time() * 1000)


def cmd_down(_a=None):
    for n in NODES:
        sh(["docker", "rm", "-f", ctr(n)], check=False)
    sh(["docker", "rm", "-f", MOCK["name"]], check=False)
    sh(["docker", "network", "rm", NET], check=False)


def collect(out):
    """Gathers every export, log and tap, whatever exists; called from the finally of cmd_run so it also runs after a failure."""
    for n in NODES:
        d = os.path.join(out, "nodes", n)
        os.makedirs(d, exist_ok=True)
        c = ctr(n)
        if sh(["docker", "inspect", "-f", "{{.State.Running}}", c], check=False).stdout.strip() != "true":
            sh(["docker", "start", c], check=False)
            time.sleep(5)
        plain(n, ["sh", "-c", "mkdir -p /home/fleet/out/" + n], check=False)
        r = sh(["docker", "exec", "-u", "fleet", c, "asom-loadgen", "export", "--out", f"/home/fleet/out/{n}", "--node-name", n], check=False, timeout=300)
        with open(os.path.join(out, "transcripts", f"export-{n}.txt"), "w") as f:
            f.write((r.stdout or "") + (r.stderr or ""))
        sh(["docker", "exec", c, "rm", "-rf", "/home/fleet/data/asom/models"], check=False)
        sh(["docker", "cp", f"{c}:/home/fleet/out/{n}/.", d], check=False)
        sh(["docker", "cp", f"{c}:/home/fleet", os.path.join(d, "home")], check=False)
        sh(["docker", "cp", f"{c}:/tmp", os.path.join(d, "tmp")], check=False)
        shutil.copy2(os.path.join(d, "home", "tap", "frames.jsonl"), os.path.join(d, "frames.jsonl")) if os.path.isfile(os.path.join(d, "home", "tap", "frames.jsonl")) else None
    md = os.path.join(out, "mock-provider")
    os.makedirs(md, exist_ok=True)
    sh(["docker", "cp", f"{MOCK['name']}:/var/log/mock/.", md], check=False)  # the mock's request-header log: the key-leak positive control (never part of the upload set)
    say("collected into " + out)


def cmd_run(a):
    out = os.path.abspath(a.out)
    os.makedirs(out, exist_ok=True)
    DIAG["dir"] = os.path.join(out, "diag")
    if a.key_file:
        fd = os.open(a.key_file, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "w") as f:
            f.write(DUMMY_KEY + "\n")
    meta = {"label": LABEL, "meshPort": MESH_PORT, "subnet": SUBNET, "nodes": {n: {"ip": v["ip"], "what": v["what"]} for n, v in NODES.items()}, "bNewIp": B_NEW_IP, "loadSeconds": a.load_seconds, "idleSeconds": a.idle_seconds}
    cmd_down()
    sh(["docker", "network", "create", "--internal", "--ipv6=false", "--subnet", SUBNET, NET])
    sudo = [] if os.geteuid() == 0 else ["sudo", "-n"]
    br = bridge_name()
    pcap = os.path.join(out, "bridge.pcap")
    os.makedirs(os.path.join(out, "transcripts"), exist_ok=True)
    dump = subprocess.Popen(sudo + ["tcpdump", "-i", br, "-U", "-n", "-w", pcap, "ip and (tcp or udp)"], stdout=subprocess.DEVNULL, stderr=open(os.path.join(out, "tcpdump.err"), "wb"))
    meta["bridge"] = br
    time.sleep(2)
    try:
        sh(["docker", "run", "-d", "--name", MOCK["name"], "--network", NET, "--ip", MOCK["ip"], "--cpus", "1", "--hostname", "fleet-mock", MOCK["image"]])
        meta["mockProvider"] = {"label": "TEST ONLY mock OpenAI-compatible provider", "ip": MOCK["ip"], "port": MOCK["port"], "provider": MOCK["provider"], "model": MOCK["model"], "onlyNode": "A"}
        for n, spec in NODES.items():
            cap = ["--cap-add", "NET_ADMIN"] if n == "B" and a.ip_change == "readdress" else []  # B changes its own address in place (see ip_b)
            # TEST ONLY: node A alone gets the provider base-URL override (a literal address of this internal network; the node refuses any other host)
            prov = ["-e", f"ASOM_TEST_PROVIDER_URLS={MOCK['provider']}=http://{MOCK['ip']}:{MOCK['port']}/v1"] if n == "A" else []
            sh(["docker", "run", "-d", "--name", ctr(n), "--network", NET, "--ip", spec["ip"], "--cpus", spec["cpus"], "--hostname", "fleet-" + n.lower()] + cap + prov
               + ["-e", f"NODE_NAME={n}", "-e", f"NODE_FLAGS={spec['flags']}", "-e", f"ENGINE={spec['engine']}", f"asomfleet-{n.lower()}:ci"])
        for n in NODES:
            wait_socket(n)
        say("five nodes up on the internal bridge " + br)
        gw = sh(["docker", "exec", ctr("A"), "cat", "/proc/net/route"]).stdout.strip().splitlines()
        meta["defaultRouteOnA"] = [l for l in gw[1:] if l.split()[1] == "00000000"] != []
        say(f"default route on A: {meta['defaultRouteOnA']} (must be False: the no-gw fingerprint)")
        if meta["defaultRouteOnA"]:
            raise RuntimeError("a node has a default route; the network is not the isolated one")

        # --- enable and confirm the LAN through the real CLI
        for n in NODES:
            asom_ok(n, "mesh", "enable", answer="y", prompt=r"Enable the mesh")
            # listing the networks is a `lan-confirm` verb too, so it needs the terminal (no iface argument: nothing to confirm, nothing is asked)
            listing = asom_ok(n, "--json", "lan", "confirm")
            ifs = json.loads(next(l for l in listing.splitlines() if l.lstrip().startswith("{")))["interfaces"]
            eth = next((i["id"] for i in ifs if i["id"] == "eth0"), None) or next(i["id"] for i in ifs if i["kind"] in ("ETHERNET", "WIFI"))
            asom_ok(n, "lan", "confirm", eth, answer="y", prompt=r"Confirm ")
            meta["nodes"][n]["lanIface"] = eth
        say("mesh enabled and eth0 confirmed on every node")

        # --- pairing: one wrong code refused, then A-B A-C A-D B-C B-D C-D and A-E
        da, de = pair("A", "E", lambda s: ["000000", "000000", "000000"])
        if da == 0 or de == 0:
            raise RuntimeError(f"a wrong code must be refused on both sides (A exit {da}, E exit {de})")
        if "status=PAIRED" in asom_ok("A", "peers"):
            raise RuntimeError("a wrong code paired something")
        meta["wrongSasRefused"] = {"aExit": da, "eExit": de}
        say(f"wrong SAS refused (A exit {da}, E exit {de})")
        for x, y in (("A", "B"), ("A", "C"), ("A", "D"), ("B", "C"), ("B", "D"), ("C", "D"), ("A", "E")):
            ex, ey = pair(x, y, lambda s: [s])
            if ex != 0 or ey != 0:
                raise RuntimeError(f"pairing {x}-{y} failed (exits {ex}, {ey})")
            say(f"paired {x}-{y}")
        for n in NODES:
            meta["nodes"][n]["tag"] = node_json(n, "mesh", "status")["nodeTag"]
        tags = {n: v["tag"] for n, v in meta["nodes"].items()}
        pairs = [("A", "B"), ("A", "C"), ("A", "D"), ("B", "C"), ("B", "D"), ("C", "D"), ("A", "E")]
        ordered = pairs + [(y, x) for x, y in pairs]
        for x, y in ordered:
            asom_ok(x, "peers", "grant", tags[y], "--scopes", "infer,state", "--route", "on", answer="y", prompt=r"Grant ")
        shared, unavailable = 0, 0
        for x, y in ordered:
            code, text = asom(x, "manifest", "share", tags[y], answer="y", prompt=r"Let .* read this device")
            if code == 0:
                shared += 1
            elif "MANIFEST_UNAVAILABLE" in text:
                unavailable += 1  # a node with no verify-run result has no manifest to approve (S3_PLAN 5: results: [] until S4); the verb is still exercised and answered, and this is recorded, not hidden
            else:
                raise RuntimeError(f"{x}: manifest share exited {code}: {text[-300:]}")
        meta["manifestShare"] = {"shared": shared, "unavailable": unavailable}
        # B to E lend (the brief). A lends too: A holds the one model (the advisor's SmolLM2) that nobody else has, which gives every other node a reason to talk to A. Without it a lender that moves
        # (B) has nothing to HELLO A about, so A never learns its new address (found in the Docker rehearsal). A's own load (stories15m) can never be placed on A: A does not hold that model.
        for n in "ABCDE":
            asom_ok(n, "lend", "on", answer="y", prompt=r"Lend this machine")
        say("grants, manifest shares and lending (B-E) done")

        # --- a DUMMY key on A, through the pty; then the advisor on A; traces on A and B
        s = Session("A", ["asom", "keys", "add", "openrouter"], TRANSCRIPTS)
        while True:
            m = s.expect(r"(New vault passphrase: |Repeat the passphrase: |Key for openrouter: |Vault passphrase: )", 60).group(1)
            s.send(DUMMY_KEY if m.startswith("Key for") else VAULT_PASS)
            if m.startswith("Key for"):
                break
        if s.finish(60)[0] != 0:
            raise RuntimeError("keys add on A failed")
        r = Session("A", ["asom", "advisor", "on", "smollm2-360m-instruct-q8"], TRANSCRIPTS)
        r.expect(r"Turn the advisor on", 60)
        r.send("y")
        meta["advisorOn"] = r.finish(120)
        for n in "AB":
            asom_ok(n, "mesh", "trace", "on")
        say("dummy key on A, advisor requested on A (state: " + str(node_json("A", "mesh", "status").get("advisor")) + "), MeshTrace on A and B")
        time.sleep(15)

        # --- cloud members (TEST ONLY mock provider): A holds the dummy key, so `openrouter` is one of A's cloud members; nobody else holds a key. Three requests on A for the cloud model
        # (answered by the mock with A's key, over A's own egress), the same request on B (no key: it must be refused and must send nothing anywhere), and A's cloud members as `mesh status` shows them.
        meta["cloud"] = {"model": MOCK["model"], "onA": [], "onB": None}
        st = node_json("A", "mesh", "status")
        meta["cloud"]["membersOnA"] = st.get("cloudMembers")
        meta["cloud"]["membersOnB"] = node_json("B", "mesh", "status").get("cloudMembers")
        for i in range(3):
            r = plain("A", ["asom", "chat", MOCK["model"], f"say something short ({i})"], check=False, timeout=180)
            meta["cloud"]["onA"].append({"exit": r.returncode, "out": (r.stdout or "")[-400:], "err": (r.stderr or "")[-300:]})
        rb = plain("B", ["asom", "chat", MOCK["model"], "say something short (B)"], check=False, timeout=180)
        meta["cloud"]["onB"] = {"exit": rb.returncode, "out": (rb.stdout or "")[-400:], "err": (rb.stderr or "")[-300:]}
        say(f"cloud requests on A: exits {[c['exit'] for c in meta['cloud']['onA']]}; on B: exit {rb.returncode}")

        # --- load and chaos
        L = a.load_seconds
        fr = [float(x) for x in a.chaos.split(",")]
        t0 = now_ms()
        meta["t0Ms"] = t0
        loads = {}
        for n, seed in (("A", 1), ("B", 2)):
            loads[n] = subprocess.Popen(["docker", "exec", "-u", "fleet", ctr(n), "asom-loadgen", "run", "--profile", "builtin:sustained", "--duration", str(L), "--seed", str(seed), "--node-name", n,
                                         "--no-export", "--out", f"/home/fleet/out/{n}"], stdout=open(os.path.join(out, "transcripts", f"loadgen-{n}.txt"), "wb"), stderr=subprocess.STDOUT)
        say(f"load started on A and B: builtin:sustained for {L} s")
        # A reference sample while the load is young, stalled or not: a healthy run's dump is what a stalled one is read against (cheap, taken once, off the main thread)
        for after, label in ((30, "load30s"), (150, "load150s")):
            threading.Thread(target=lambda after=after, label=label: (time.sleep(after), diag_all(label)), daemon=True).start()
        # A learns a lender's endpoint only from that lender's own HELLO, and a lender that never requests never sends one (found in the Docker rehearsal: A reached 2 or 3 of its 4 lenders,
        # varying from run to run, and never the scripted one). While A's load keeps A's listener open, C, D and E each make ONE short request for the one model only A holds: that needs a peer,
        # so each dials A and its HELLO carries its endpoint. (The sustained load itself is not touched; these requests are answered by "no peer" and are not part of any count.)
        time.sleep(15)
        def intro_burst(n):
            # a 6 s burst ends in seconds on a healthy fleet (runs 5f9711a and 318df37); 120 s is generous. A timeout is a stall: dump every node's threads BEFORE anything is killed
            try:
                plain(n, ["asom-loadgen", "run", "--profile", "builtin:burst", "--duration", "6", "--concurrency", "1", "--seed", "9", "--model", "smollm2-360m-instruct-q8", "--node-name", n + "-intro", "--no-export", "--out", f"/home/fleet/out/{n}-intro"], check=False, timeout=120)
            except subprocess.TimeoutExpired:
                say(f"{n}'s intro burst did not finish in 120 s: the fleet is stalled")
                meta.setdefault("stalls", []).append({"at": "intro-" + n, "ms": now_ms()})
                diag_all("intro-timeout")

        intro = [threading.Thread(target=intro_burst, args=(n,)) for n in "CDE"]
        for t in intro:
            t.start()
        for t in intro:
            t.join()
        say("C, D and E introduced themselves to A (one short request burst each, while A's listener was open)")
        chaos = {}

        def at(frac, label, fn):
            wait = t0 / 1000 + frac * L - time.time()
            if wait > 0:
                time.sleep(wait)
            chaos[label + "Ms"] = now_ms()
            say(f"chaos {label} at +{(now_ms() - t0) // 1000}s")
            try:
                fn()
            except Exception as e:  # recorded, never swallowed: fleet_assert fails the run if a chaos step did not happen
                chaos.setdefault("errors", []).append(f"{label}: {e}")
                say(f"chaos {label} FAILED: {e}")

        # `[d]` keeps this script's own `sh -c` (whose text holds the pattern) from matching itself; the JVM and any wrapper of the sustained loadgen both match and are both stopped.
        def signal_load(n, sig):
            r = sh(["docker", "exec", "-u", "root", ctr(n), "sh", "-c",
                    f"c=0; for p in /proc/[0-9]*; do if grep -qa 'builtin:sustaine[d]' $p/cmdline 2>/dev/null; then kill -{sig} ${{p#/proc/}} && c=$((c+1)); fi; done; echo $c"], check=False, timeout=30)
            try:
                return int((r.stdout or "0").strip().splitlines()[-1])
            except (ValueError, IndexError):
                return 0

        def pause_load(n):
            k = signal_load(n, "STOP")
            say(f"{n}'s sustained load paused ({k} processes stopped) so the address-change hello is not queued behind its own backlog")
            chaos[f"{n}LoadPaused"] = k
            return k > 0

        def resume_load(n):
            k = signal_load(n, "CONT")
            say(f"{n}'s sustained load resumed ({k} processes continued)")

        def drain(n):
            # B's ledger stops growing once the requests that were in flight at the pause have finished (or the cap is reached; the hello below does not need more than a quiet node)
            last, still = -1, 0
            for _ in range(60):
                lg = sh(["docker", "exec", "-u", "fleet", ctr(n), "sh", "-c", "wc -l < /home/fleet/state/asom/ledger/ledger.jsonl"], check=False, timeout=30)
                cur = (lg.stdout or "").strip()
                still = still + 1 if cur == last else 0
                last = cur
                if still >= 3:
                    break
                time.sleep(2)
            say(f"{n} drained: ledger at {last} lines, steady for {still} polls")

        def kill_c():
            r = sh(["docker", "kill", ctr("C")], check=False)
            if r.returncode != 0:
                # "cannot kill container: PID is zombie" (run 50791826804): the main process is stuck in exit. Show where its threads were, and the host's disk and memory pressure, then fail the step as before
                meta.setdefault("stalls", []).append({"at": "killC", "ms": now_ms(), "err": (r.stderr or r.stdout or "")[-300:]})
                diag_all("killC-failed")
                raise RuntimeError(f"docker kill {ctr('C')} -> exit {r.returncode}: {(r.stderr or r.stdout or '')[-300:]}")

        def start_c():
            sh(["docker", "start", ctr("C")])
            wait_socket("C")
            asom_ok("C", "lend", "on", answer="y", prompt=r"Lend this machine")

        def ip_b():
            paused = pause_load("B")  # before the move: nothing of B's backlog is then in flight over the address that is about to disappear
            try:
                if a.ip_change == "readdress":
                    # a DHCP renewal in the same subnet: the SAME interface (same ifindex, same name) gets another address. This is the case the confirmation-binds-an-interface rule is about.
                    # Delete first, then add: adding the new address first makes it a SECONDARY of the old one, and deleting the old primary then removes both (the first rehearsal left B with no address at all).
                    sh(["docker", "exec", "-u", "root", ctr("B"), "sh", "-c", f"ip addr del {NODES['B']['ip']}/24 dev eth0 && ip addr add {B_NEW_IP}/24 dev eth0"])
                else:
                    # the brief's form: disconnect and connect --ip. Docker removes the veth and makes a NEW one, so the node sees a NEW adapter (a new ifindex) that is not confirmed: the node stays
                    # dark until the owner confirms it again (run 3 of the Docker rehearsal showed `eth0 ifindex:3 confirmation NONE`, listener bound to nothing). Kept as an option, not the default.
                    sh(["docker", "network", "disconnect", NET, ctr("B")])
                    sh(["docker", "network", "connect", "--ip", B_NEW_IP, NET, ctr("B")])
                # B's next HELLO to A carries its new endpoint. B only talks to A when it has a reason (a request that needs A, the one model only A holds), so B is given one, while A's load keeps
                # A's listener open.
                # Hosted fleet runs 2026-12-17/18: the B-hello burst never finished in 180 s and B first dialled A at +956..+967 s. Not B's backlog (run 50303017696 paused it and drained B, and
                # the same delay came back): B's SESSIONS were opened from the address that disappeared, so its frames went into dead sockets, nothing came back, and the node held them as
                # established until the kernel gave up (B's ledger shows every session closing at +964..+973 s, then HELLOs to A, C and D within 9 s). The node now closes such a session
                # after 90 s of silence (SessionLimits.SILENT_PEER_MS), so the burst waits for that (timeout 300 s). B's load is still paused around the move so its backlog is not in flight
                # over the address that is about to disappear. The assertion (A must learn B's new address from B's HELLO and place work on B) is unchanged.
            except Exception:
                if paused:
                    resume_load("B")
                raise
            try:
                if paused:
                    drain("B")
                b_hello()
            finally:
                if paused:
                    resume_load("B")

        def b_hello():
            time.sleep(6)
            try:
                r = plain("B", ["asom-loadgen", "run", "--profile", "builtin:burst", "--duration", "6", "--concurrency", "1", "--seed", "11", "--model", "smollm2-360m-instruct-q8", "--node-name", "B-hello", "--no-export", "--out", "/home/fleet/out/B-hello"], check=False, timeout=300)
                chaos.setdefault("bHelloExit", r.returncode)
            except subprocess.TimeoutExpired as e:
                # decisive diagnostics instead of a bare timeout: what the burst printed and what B's node answered at that moment (a 6 s burst that outlives 180 s means a request never completed)
                part = lambda b: (b.decode("utf-8", "replace") if isinstance(b, bytes) else (b or ""))[-600:]
                say(f"B-hello burst timed out; partial stdout: {part(e.stdout)!r} stderr: {part(e.stderr)!r}")
                st = sh(["docker", "exec", "-u", "fleet", ctr("B"), "asom", "--json", "mesh", "status"], check=False, timeout=30)
                say(f"B mesh status after the timeout: exit {st.returncode} {(st.stdout or st.stderr)[-500:]!r}")
                # decisive for the open question (did the burst's requests ever leave B's admission, or did they sit behind B's own backlog?): B's ledger as it stands, the rows it wrote
                # since the burst began, and whether any is a placement for the burst's model; and the number of connections B's control socket holds open
                lg = sh(["docker", "exec", "-u", "fleet", ctr("B"), "sh", "-c",
                         "f=$(ls /home/fleet/.local/share/asom/ledger.jsonl /home/fleet/asom/ledger.jsonl 2>/dev/null | head -1); [ -n \"$f\" ] || f=$(find /home/fleet -name 'ledger*.jsonl' | head -1); echo \"$f\"; wc -l < \"$f\"; tail -n 400 \"$f\" | grep -c smollm2; tail -n 3 \"$f\" | cut -c1-260"],
                        check=False, timeout=30)
                say(f"B ledger at the B-hello timeout (file, lines, rows naming smollm2 in the last 400, last 3 rows): {(lg.stdout or lg.stderr)[-900:]!r}")
                ss = sh(["docker", "exec", "-u", "root", ctr("B"), "sh", "-c", "ss -tn state established 2>/dev/null | wc -l; ss -tnp 2>/dev/null | grep -c asom || true"], check=False, timeout=30)
                say(f"B established TCP connections / asom ones at the timeout: {(ss.stdout or ss.stderr)[-80:]!r}")
                chaos["bHelloTimeoutAtMs"] = now_ms()
                meta.setdefault("stalls", []).append({"at": "bHello", "ms": now_ms()})
                diag_all("bHello-timeout")
                raise

        def revoke_d():
            meta["aFramesBeforeRevoke"] = int(plain("A", ["sh", "-c", "wc -l < /home/fleet/tap/frames.jsonl"]).stdout.strip() or 0)
            asom_ok("A", "peers", "revoke", tags["D"])
            meta["peersOnAAfterRevoke"] = plain("A", ["asom", "peers"]).stdout

        threads = [threading.Thread(target=at, args=(fr[i], lab, fn)) for i, (lab, fn) in enumerate((("killC", kill_c), ("startC", start_c), ("ipChangeB", ip_b), ("revokeD", revoke_d)))]
        for t in threads:
            t.start()
        for t in threads:
            t.join()
        # D's next frames after the revoke: a short burst from D itself (it must find A gone)
        probe = subprocess.run(["docker", "exec", "-u", "fleet", ctr("D"), "asom-loadgen", "run", "--profile", "builtin:burst", "--duration", "10", "--seed", "4", "--node-name", "D", "--no-export", "--out", "/home/fleet/out/D"],
                               capture_output=True, text=True, timeout=300)
        meta["dProbeAfterRevokeExit"] = probe.returncode
        for n, p in loads.items():
            try:
                # The load runs L seconds and then finishes the requests still queued: ending takes minutes on a slow fleet, an hour on a stalled one (A had 1400 queued requests of 25 s each in run
                # 50791826804). 300 s past L is room for a slow run; beyond it the run is stalled, and it fails here with the evidence, not 1200 s later with none.
                p.wait(timeout=L + 300)
            except subprocess.TimeoutExpired:
                say(f"{n}'s sustained load did not finish within {L + 300} s: the fleet is stalled")
                meta.setdefault("stalls", []).append({"at": "load-wait-" + n, "ms": now_ms()})
                meta["chaos"] = chaos
                diag_all("load-wait-timeout")
                for m in loads:
                    signal_load(m, "KILL")
                raise RuntimeError(f"{n}'s sustained load did not finish within {L + 300} s (see diag/ in the upload)")
        meta["loadEndMs"] = now_ms()
        meta["chaos"] = chaos
        say("load finished; settling 20 s, then the idle window")
        time.sleep(20)
        meta["idle"] = {"fromMs": now_ms()}
        time.sleep(a.idle_seconds)
        meta["idle"]["toMs"] = now_ms()
        say(f"idle window {a.idle_seconds} s done")
    finally:
        meta["tcpdumpStoppedMs"] = now_ms()
        dump.send_signal(signal.SIGINT)
        try:
            dump.wait(30)
        except subprocess.TimeoutExpired:
            dump.kill()
        with open(os.path.join(out, "transcripts", "cli.json"), "w") as f:
            json.dump(TRANSCRIPTS, f)  # the transcript holds what the CLI printed; secrets are never echoed by the daemon's tty handling, and fleet_assert greps this file too
        with open(os.path.join(out, "meta.json"), "w") as f:
            json.dump(meta, f, indent=1)
        try:
            collect(out)
        except Exception as e:  # never mask the original failure
            say(f"collection failed: {e}")

    cmd_down()
    return 0


def main(argv):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    i = sub.add_parser("images")
    i.add_argument("--work", required=True)
    i.add_argument("--pkgs", required=True)
    i.add_argument("--kit", required=True)
    i.add_argument("--loadgen", required=True)
    i.add_argument("--engine", default=None)
    i.add_argument("--models", default=None)
    i.add_argument("--build-arg", action="append", default=[])
    i.add_argument("--build-network", default=None)
    r = sub.add_parser("run")
    r.add_argument("--out", required=True)
    r.add_argument("--load-seconds", type=int, default=600)
    r.add_argument("--idle-seconds", type=int, default=180)
    r.add_argument("--key-file", default=None, help="where the generated DUMMY key is written (0600), for fleet_assert.py's grep; it is never put in the artifact directory")
    r.add_argument("--ip-change", default="readdress", choices=["readdress", "reconnect"], help="how B's address changes: in place on the same interface (default), or docker network disconnect/connect --ip (a NEW interface)")
    r.add_argument("--chaos", default="0.3,0.5,0.6,0.8", help="fractions of the load time for: kill C, start C, change B's address, revoke D")
    sub.add_parser("down")
    a = ap.parse_args(argv)
    return {"images": cmd_images, "run": cmd_run, "down": cmd_down}[a.cmd](a) or 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
