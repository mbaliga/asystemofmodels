#!/usr/bin/env python3
"""C18 weak-host test (S3 stage C, acceptance 4). Linux, root (or sudo) for `ip netns` and `nft`; the NODE runs as an unprivileged user. Standard library only.

    c18-netns.py --prefix <dir holding bin/asom-node and bin/asom> [--user-prefix "<cmd>"] [--evidence <file.jsonl>] [--sudo "sudo -n"]

Three network namespaces are joined to the node's by two veth pairs: `lan` (10.77.1.0/24, the network the owner confirms) and `other` (10.77.2.0/24, not confirmed). The REAL
packaged node and CLI run inside the node namespace as an unprivileged user:
  0. QUIESCENCE (with --quiesce-seconds): in the node namespace (only lo and the two veths exist; IPv6 is off there so kernel autoconf cannot be mistaken for the node) an UNFILTERED
     tcpdump runs once with the node started and the mesh OFF, and once with the mesh enabled and a network confirmed but nothing to do. Every packet on any port counts (UDP broadcast,
     DNS, any outbound connection); a positive control proves the capture is not blind,
  1. `asom mesh enable` and `asom lan confirm ifindex:<lan veth>` (the real tty handoff, under a pty); only the lan veth is confirmed,
  2. `asom pair show` is held open (a pairing window is a reason to listen): `ss -ltn` in the node namespace shows exactly 10.77.1.1:<port>, never a wildcard or the other veth's address,
  3. a peer on `lan` can connect; a peer on `other`, given a route to the confirmed address (10.77.1.1/32 via 10.77.2.1), CAN ALSO connect: the weak host model exposure, printed,
  4. `asom doctor --rule-only` prints the nftables rule (the documented INSTALL.md pipeline: `asom doctor --rule-only | nft -f -`) and `asom doctor`  reports `weak-host exposure: rule absent` (read with CAP_NET_ADMIN; `unknown` without it) -- the rule is applied by THIS TEST, as the
     owner would, never by asom,
  5. after the rule: `other` can no longer connect, `lan` still can, and `asom doctor` reports `rule present`.
The node never edits a firewall; the test applies the rule through exactly `asom doctor --rule-only | nft -f -`.
LAB evidence: VIRTUALIZED, NOT DEVICE EVIDENCE.
"""
import argparse, json, os, platform, pty, re, select, shlex, signal, socket, subprocess, sys, tempfile, time

NS = {"node": "c18node", "lan": "c18lan", "other": "c18other"}


def sh(cmd, check=True, **kw):
    r = subprocess.run(cmd, shell=isinstance(cmd, str), capture_output=True, text=True, **kw)
    if check and r.returncode != 0:
        raise RuntimeError(f"{cmd}: exit {r.returncode}: {r.stdout}{r.stderr}")
    return r


class Pty:
    def __init__(self, cmd, env):
        self.pid, self.fd = pty.fork()
        if self.pid == 0:
            os.execvpe(cmd[0], cmd, env)
        self.buf = ""
        self.pos = 0

    def expect(self, rx, timeout=60):
        end = time.time() + timeout
        r = re.compile(rx)
        while time.time() < end:
            m = r.search(self.buf, self.pos)
            if m:
                self.pos = m.end()
                return m
            s, _, _ = select.select([self.fd], [], [], 0.3)
            if s:
                try:
                    d = os.read(self.fd, 65536)
                except OSError:
                    d = b""
                if not d:
                    break
                self.buf += d.decode("utf-8", "replace").replace("\r\n", "\n")
        raise RuntimeError(f"timeout waiting for /{rx}/ in {self.buf[-300:]!r}")

    def write(self, s):
        os.write(self.fd, s.encode())

    def finish(self, timeout=60):
        end = time.time() + timeout
        while time.time() < end:
            p, st = os.waitpid(self.pid, os.WNOHANG)
            if p:
                return os.waitstatus_to_exitcode(st)
            try:
                s, _, _ = select.select([self.fd], [], [], 0.2)
                if s:
                    self.buf += os.read(self.fd, 65536).decode("utf-8", "replace")
            except OSError:
                pass
        os.kill(self.pid, signal.SIGKILL)
        os.waitpid(self.pid, 0)
        return -9

    def kill(self):
        try:
            os.kill(self.pid, signal.SIGKILL)
            os.waitpid(self.pid, 0)
        except (ProcessLookupError, ChildProcessError):
            pass


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--prefix", required=True)
    ap.add_argument("--user", default="setpriv --reuid=65534 --regid=65534 --clear-groups", help="command prefix that drops to the unprivileged user")
    ap.add_argument("--evidence", default=None)
    ap.add_argument("--quiesce-seconds", type=int, default=0, help="idle capture before the pairing window: no packet to or from the mesh port (CI: 180)")
    ap.add_argument("--sudo", default="", help="prefix for the privileged commands when not root, e.g. 'sudo -n'")
    a = ap.parse_args()
    sudo = shlex.split(a.sudo)
    ok_all = True
    steps = []

    def rec(step, ok, detail):
        nonlocal ok_all
        ok_all = ok_all and ok
        print(("ok   " if ok else "FAIL ") + step + ": " + detail, flush=True)
        steps.append({"step": step, "ok": ok, "detail": detail, "os": platform.system(), "arch": platform.machine(), "label": "VIRTUALIZED - NOT DEVICE EVIDENCE"})

    def ipns(ns, *cmd, user=False, caps=False, check=True):
        pre = sudo + ["ip", "netns", "exec", NS[ns]]
        if user:
            pre += shlex.split(a.user)
            if caps:
                pre += ["--inh-caps=+net_admin", "--ambient-caps=+net_admin", "--bounding-set=+net_admin"] if "setpriv" in a.user else []
        return sh(pre + list(cmd), check=check)

    home = tempfile.mkdtemp(prefix="asom-c18-")
    os.chmod(home, 0o777)
    env = dict(os.environ, HOME=home, XDG_RUNTIME_DIR=home, XDG_STATE_HOME=home + "/s", XDG_DATA_HOME=home + "/d")
    env.pop("JAVA_TOOL_OPTIONS", None)
    nodeproc = None
    held = None
    try:
        for ns in NS.values():
            sh(sudo + ["ip", "netns", "del", ns], check=False)
        for ns in NS.values():
            sh(sudo + ["ip", "netns", "add", ns])
            sh(sudo + ["ip", "netns", "exec", ns, "ip", "link", "set", "lo", "up"])
            for k in ("all", "default"):
                sh(sudo + ["ip", "netns", "exec", ns, "sysctl", "-q", "-w", f"net.ipv6.conf.{k}.disable_ipv6=1"], check=False)
        for (n, peer, a_ip, b_ip, nn, pn) in (("c18vl0", "c18vl1", "10.77.1.1/24", "10.77.1.2/24", "node", "lan"), ("c18vo0", "c18vo1", "10.77.2.1/24", "10.77.2.2/24", "node", "other")):
            sh(sudo + ["ip", "link", "add", n, "type", "veth", "peer", "name", peer])
            sh(sudo + ["ip", "link", "set", n, "netns", NS[nn]]); sh(sudo + ["ip", "link", "set", peer, "netns", NS[pn]])
            ipns(nn, "ip", "addr", "add", a_ip, "dev", n); ipns(nn, "ip", "link", "set", n, "up")
            ipns(pn, "ip", "addr", "add", b_ip, "dev", peer); ipns(pn, "ip", "link", "set", peer, "up")
        links = json.loads(ipns("node", "ip", "-j", "link", "show", "c18vl0").stdout)
        lan_idx = links[0]["ifindex"]
        rec("topology", True, f"namespaces node/lan/other joined by veths; the confirmed adapter is c18vl0 (ifindex {lan_idx}, 10.77.1.1); c18vo0 (10.77.2.1) is not confirmed")

        node_cmd = sudo + ["ip", "netns", "exec", NS["node"]] + shlex.split(a.user) + ["env", f"HOME={home}", f"XDG_RUNTIME_DIR={home}", f"XDG_STATE_HOME={home}/s", f"XDG_DATA_HOME={home}/d",
                                                                                         os.path.join(a.prefix, "bin/asom-node"), "--foreground"]
        errf = open(os.path.join(home, "node.err"), "wb")
        nodeproc = subprocess.Popen(node_cmd, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=errf, env=env)
        end = time.time() + 120
        while time.time() < end and b"control-socket=" not in open(os.path.join(home, "node.err"), "rb").read():
            if nodeproc.poll() is not None:
                raise RuntimeError("node exited: " + open(os.path.join(home, "node.err"), "rb").read().decode()[-300:])
            time.sleep(0.3)
        cli = lambda *args: sudo + ["ip", "netns", "exec", NS["node"]] + shlex.split(a.user) + ["env", f"HOME={home}", f"XDG_RUNTIME_DIR={home}", f"XDG_STATE_HOME={home}/s", f"XDG_DATA_HOME={home}/d",
                                                                                                      os.path.join(a.prefix, "bin/asom"), "--mode=foreground", *args]

        def capture(label, seconds, probe_fn=None):
            """Unfiltered tcpdump in the node namespace (any interface, any port). Returns the packet count, or -1 when tcpdump did not say."""
            pcap = os.path.join(home, label + ".pcap")
            cap = subprocess.Popen(sudo + ["ip", "netns", "exec", NS["node"], "tcpdump", "-i", "any", "-n", "-U", "-w", pcap], stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
            time.sleep(2)
            if probe_fn:
                probe_fn()
            time.sleep(seconds)
            cap.send_signal(signal.SIGINT)
            err = cap.communicate(timeout=60)[1].decode("utf-8", "replace")
            m = re.search(r"(\d+) packets? captured", err)
            return int(m.group(1)) if m else -1

        if a.quiesce_seconds:
            n_off = capture("off", a.quiesce_seconds)
            ss_off = ipns("node", "ss", "-ltnH").stdout
            tcp_off = [l.split()[3] for l in ss_off.splitlines() if len(l.split()) > 3]
            rec("quiescence-mesh-off", n_off == 0, f"{a.quiesce_seconds} s with the node started and the mesh OFF: unfiltered tcpdump -i any in the node namespace captured {n_off} packets (any port); TCP listeners in the namespace = {tcp_off}")

        def yes(*args, prompt):
            p = Pty(cli(*args), env)
            p.expect(prompt); p.write("y\n")
            return p.finish()
        rc1 = yes("mesh", "enable", prompt="Enable the mesh")
        rc2 = yes("lan", "confirm", f"ifindex:{lan_idx}", prompt="Confirm ")
        st = json.loads(subprocess.run(cli("mesh", "status", "--json"), capture_output=True, text=True, env=env).stdout)
        states = {n["id"]: n["confirmation"] for n in st["networks"]}
        port = st["port"]
        rec("confirm-only-lan", rc1 == 0 and rc2 == 0 and states.get(f"ifindex:{lan_idx}") == "MATCH" and sum(1 for v in states.values() if v == "MATCH") == 1,
            f"enable exit {rc1}, confirm exit {rc2}; confirmation by network: {states}")

        if a.quiesce_seconds:
            # QUIESCENCE: mesh enabled, a network confirmed, nothing to do (no pairing window, no lending, no borrowing). No probe is sent during the capture.
            ss0 = ipns("node", "ss", "-ltnH").stdout
            idle_listeners = [l.split()[3] for l in ss0.splitlines() if l.split()[3].endswith(f":{port}")]
            n = capture("idle", a.quiesce_seconds)
            rec("quiescence-no-packets", n == 0 and not idle_listeners, f"{a.quiesce_seconds} s idle with the mesh enabled and a network confirmed: unfiltered tcpdump -i any captured {n} packets (any port); mesh-port listeners = {idle_listeners}")
            probe = ("import socket\ns=socket.socket(); s.settimeout(3)\ntry:\n s.connect(('10.77.1.1',%d)); print('CONNECTED')\nexcept ConnectionRefusedError:\n print('REFUSED')\nexcept Exception as e:\n print('OTHER', type(e).__name__)\n" % port)
            refused = "REFUSED" in ipns("lan", "python3", "-c", probe, check=False).stdout
            # positive control: the same unfiltered capture sees the refusal packets of one probe, so "0 packets" above was not a blind capture
            n2 = capture("ctl", 1, lambda: ipns("lan", "python3", "-c", probe, check=False))
            rec("quiescence-positive-control", n2 > 0, f"the same unfiltered capture saw {n2} packets during one probe")
            rec("idle-connect-refused", refused, "after the capture, a connect to the confirmed address on the mesh port is refused (no listener)")

        # the pairing window is a reason to listen; the pty session stays open for the rest of the test
        held = Pty(cli("pair", "show"), env)
        held.expect(r"Pairing window open", 60)
        time.sleep(1.5)
        ss = ipns("node", "ss", "-ltnH").stdout
        listeners = [l.split()[3] for l in ss.splitlines() if l.split()[3].endswith(f":{port}")]
        rec("ss-only-confirmed-address", listeners == [f"10.77.1.1:{port}"], f"ss -ltn in the node namespace: mesh-port listeners = {listeners} (want exactly ['10.77.1.1:{port}'], no wildcard)")

        def can_connect(ns, timeout=3.0):
            code = ("import socket,sys\ns=socket.socket(); s.settimeout(%s)\n"
                    "try:\n s.connect(('10.77.1.1',%d)); print('CONNECTED')\nexcept Exception as e:\n print('FAILED', type(e).__name__)\n" % (timeout, port))
            return "CONNECTED" in ipns(ns, "python3", "-c", code, check=False).stdout

        rec("lan-peer-connects", can_connect("lan"), "a peer on the confirmed network reaches 10.77.1.1:%d" % port)
        ipns("other", "ip", "route", "add", "10.77.1.1/32", "via", "10.77.2.1")
        exposed = can_connect("other")
        rec("exposure-proven", exposed, "a host on the NOT confirmed network, with a route to the confirmed address, %s connect to 10.77.1.1:%d (weak host model; IC-1: asom does not change the firewall)" % ("CAN" if exposed else "can NOT", port))

        doc = subprocess.run(cli("doctor"), capture_output=True, text=True, env=env).stdout
        ruleonly = subprocess.run(cli("doctor", "--rule-only"), capture_output=True, text=True, env=env)
        rule = ruleonly.stdout
        print("--- the rule `asom doctor --rule-only` printed ---\n" + rule + "--- end ---")
        before_cap = subprocess.run(sudo + ["ip", "netns", "exec", NS["node"]] + shlex.split(a.user) + ["--inh-caps=+net_admin", "--ambient-caps=+net_admin", "--bounding-set=+net_admin", "env", f"HOME={home}", f"XDG_RUNTIME_DIR={home}", f"XDG_STATE_HOME={home}/s", f"XDG_DATA_HOME={home}/d", os.path.join(a.prefix, "bin/asom"), "--mode=foreground", "doctor"], capture_output=True, text=True, env=env).stdout
        rec("doctor-prints-rule", "iifname != { \"c18vl0\" } tcp dport %d drop" % port in doc and "weak-host exposure: rule unknown" in doc, "doctor printed the rule for the confirmed adapter by NAME; without CAP_NET_ADMIN it says `unknown`")
        rec("doctor-absent", "weak-host exposure: rule absent" in before_cap, "with CAP_NET_ADMIN the read-only check says: " + ([l for l in before_cap.splitlines() if l.startswith("weak-host exposure")] or ["?"])[0])

        # the documented pipeline: `asom doctor --rule-only | nft -f -` (nft in the node namespace; the asom side unprivileged, as the owner runs it)
        rec("rule-only-pure", ruleonly.returncode == 0 and all(l.startswith(("#", "table ", "  ", "}")) for l in rule.splitlines() if l.strip()) and "weak-host exposure" not in rule, "doctor --rule-only printed only rule lines and exited 0")
        piped = subprocess.run(sudo + ["ip", "netns", "exec", NS["node"], "nft", "-f", "-"], input=rule, capture_output=True, text=True)
        rec("rule-applied-by-pipeline", piped.returncode == 0, f"`asom doctor --rule-only | nft -f -` exit {piped.returncode} {piped.stderr.strip()[:150]}")
        blocked = not can_connect("other")
        rec("rule-blocks-other", blocked, "after the owner applies the printed rule (nft -f), the `other` host can no longer connect")
        rec("lan-still-connects", can_connect("lan"), "the confirmed network still reaches the port")
        after = subprocess.run(sudo + ["ip", "netns", "exec", NS["node"]] + shlex.split(a.user) + ["--inh-caps=+net_admin", "--ambient-caps=+net_admin", "--bounding-set=+net_admin", "env", f"HOME={home}", f"XDG_RUNTIME_DIR={home}", f"XDG_STATE_HOME={home}/s", f"XDG_DATA_HOME={home}/d", os.path.join(a.prefix, "bin/asom"), "--mode=foreground", "doctor"], capture_output=True, text=True, env=env).stdout
        rec("doctor-present", "weak-host exposure: rule present" in after, "doctor now says: " + ([l for l in after.splitlines() if l.startswith("weak-host exposure")] or ["?"])[0])
    except Exception as e:
        rec("error", False, str(e)[:400])
    finally:
        if held:
            held.kill()
        if nodeproc and nodeproc.poll() is None:
            nodeproc.terminate()
            try:
                nodeproc.wait(30)
            except subprocess.TimeoutExpired:
                nodeproc.kill()
        for ns in NS.values():
            sh(sudo + ["ip", "netns", "del", ns], check=False)
        if a.evidence:
            with open(a.evidence, "a") as f:
                for s in steps:
                    f.write(json.dumps(s) + "\n")
    return 0 if ok_all else 1


if __name__ == "__main__":
    sys.exit(main())
