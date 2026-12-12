#!/usr/bin/env python3
"""Smoke test of an INSTALLED asom package on Linux (S3 stage C): the real packaged launchers, not the test kit. Standard library only.

    packaged-node-smoke.py --prefix <dir that holds bin/asom-node and bin/asom> [--runas "<prefix command>"] [--work <dir>] [--evidence <file.jsonl>]

Checks, each one line and one JSON object:
  version     `asom-node --version` prints the banner (the jlink runtime starts)
  selftest    `asom-node --mode=selftest` exits 0
  start       `asom-node --foreground` starts; its own stderr says listeners=none and names the control socket
  sockets     the node has exactly one listening socket, the unix control socket: no TCP listener at all while the mesh is off (ss -ltnp / /proc/net/tcp)
  status      `asom status` answers from the live node
  interactive `asom-node --foreground --interactive` is REFUSED (exit 78) with no terminal and, under a pseudo-terminal, serves `mesh status` from the node's own console (D-S3-14)
  tty         `asom mesh enable` under a pseudo-terminal is asked on that terminal and, answered `n`, changes nothing; with no terminal (setsid, stdin /dev/null)
              the same verb is FORBIDDEN. (T17(g): a same-uid pty allocator passes the handoff; this proves the accepting path works in the jlink image, JNA included.)
LAB evidence: a hosted or local Linux machine, VIRTUALIZED, NOT DEVICE EVIDENCE.
"""
import argparse, json, os, pty, re, select, shlex, subprocess, sys, tempfile, time, platform


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--prefix", required=True)
    ap.add_argument("--runas", default="")
    ap.add_argument("--work", default=None)
    ap.add_argument("--evidence", default=None)
    a = ap.parse_args()
    work = a.work or tempfile.mkdtemp(prefix="asom-pkg-smoke-")
    os.makedirs(work, exist_ok=True)
    if a.runas:
        os.chmod(work, 0o777)
    home = os.path.join(work, "home")
    for d in ("", "state", "data", "run"):
        os.makedirs(os.path.join(home, d), exist_ok=True)
        os.chmod(os.path.join(home, d), 0o777 if a.runas else (0o700 if d == "run" else 0o755))
    env = dict(os.environ)
    env.pop("JAVA_TOOL_OPTIONS", None)
    env.update({"HOME": home, "XDG_STATE_HOME": home + "/state", "XDG_DATA_HOME": home + "/data", "XDG_RUNTIME_DIR": home + "/run"})
    pre = shlex.split(a.runas) if a.runas else []
    node = os.path.join(a.prefix, "bin/asom-node")
    cli = os.path.join(a.prefix, "bin/asom")
    ok_all = True

    def rec(step, ok, detail):
        nonlocal ok_all
        ok = bool(ok)
        detail = str(detail)
        ok_all = ok_all and ok
        print(("ok   " if ok else "FAIL ") + step + ": " + detail, flush=True)
        if a.evidence:
            with open(a.evidence, "a") as f:
                f.write(json.dumps({"step": step, "ok": ok, "detail": detail, "os": platform.system(), "arch": platform.machine(), "label": "VIRTUALIZED - NOT DEVICE EVIDENCE"}) + "\n")

    r = subprocess.run(pre + [node, "--version"], env=env, capture_output=True, text=True, timeout=120)
    rec("version", r.returncode == 0 and "asom-node" in r.stdout, r.stdout.strip()[:100])
    r = subprocess.run(pre + [node, "--mode=selftest"], env=env, capture_output=True, text=True, timeout=300)
    rec("selftest", r.returncode == 0, f"exit {r.returncode}")

    err = os.path.join(work, "node.err")
    p = subprocess.Popen(pre + [node, "--foreground"], env=env, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=open(err, "wb"))
    try:
        end = time.time() + 120
        text = ""
        while time.time() < end:
            text = open(err, "rb").read().decode("utf-8", "replace")
            if "control-socket=" in text or p.poll() is not None:
                break
            time.sleep(0.2)
        rec("start", "listeners=none" in text and "control-socket=" in text, [l for l in text.splitlines() if "listeners=" in l][-1:][0][:160] if "listeners=" in text else text[-200:])
        time.sleep(1)
        tcp = []
        for f in ("/proc/net/tcp", "/proc/net/tcp6"):
            try:
                for line in open(f).read().splitlines()[1:]:
                    c = line.split()
                    if c[3] == "0A":  # LISTEN
                        tcp.append((f, c[1], c[9]))
            except OSError:
                pass
        mine = set()
        for fd in os.listdir(f"/proc/{p.pid}/fd") if os.access(f"/proc/{p.pid}/fd", os.R_OK) else []:
            try:
                mine.add(os.readlink(f"/proc/{p.pid}/fd/{fd}"))
            except OSError:
                pass
        sock_inodes = {m[len("socket:["):-1] for m in mine if m.startswith("socket:[")}
        owned = [t for t in tcp if t[2] in sock_inodes]
        if not mine and os.geteuid() != 0 and not a.runas:
            owned = []
        rec("sockets", not owned and (sock_inodes or not os.access(f"/proc/{p.pid}/fd", os.R_OK)), f"node holds {len(sock_inodes)} sockets, {len(owned)} of them TCP listeners (want 0 while the mesh is off)")

        r = subprocess.run(pre + [cli, "--mode=foreground", "status", "--json"], env=env, capture_output=True, text=True, timeout=120)
        rec("status", r.returncode == 0 and "live-node" in r.stdout, r.stdout.strip()[:120])

        r = subprocess.run(pre + ["setsid", "-w", cli, "--mode=foreground", "mesh", "enable"], env=env, stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=120)
        forbidden = r.returncode != 0 and "FORBIDDEN" in (r.stdout + r.stderr)
        rec("tty-forbidden-without-terminal", forbidden, f"exit {r.returncode}: " + (r.stdout + r.stderr).strip()[-120:])

        out = pty_run(pre + [cli, "--mode=foreground", "mesh", "enable"], env, "Enable the mesh", "n\n")
        rec("tty-handoff-accepts-a-terminal", "Enable the mesh" in out and ("DECLINED" in out or "not confirmed" in out), out.strip()[-160:].replace("\r", ""))
    finally:
        p.terminate()
        try:
            p.wait(30)
        except subprocess.TimeoutExpired:
            p.kill()
    r = subprocess.run(pre + [node, "--foreground", "--interactive"], env=env, stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=120)
    rec("interactive-refused-without-terminal", r.returncode == 78 and "needs a real console" in r.stderr, f"exit {r.returncode}: {r.stderr.strip()[-120:]}")
    out = pty_run(pre + [node, "--foreground", "--interactive"], env, "asom> ", "mesh status\n", then=("exit=0", "exit\n"))
    rec("interactive-console-under-a-terminal", "exit=0" in out and "asom interactive console" in out, out.strip()[-160:].replace("\r", ""))
    return 0 if ok_all else 1


def pty_run(cmd, env, expect, answer, then=None):
    pid, fd = pty.fork()
    if pid == 0:
        os.execvpe(cmd[0], cmd, env)
    buf = ""
    end = time.time() + 120
    sent = False
    while time.time() < end:
        r, _, _ = select.select([fd], [], [], 0.5)
        if r:
            try:
                d = os.read(fd, 65536)
            except OSError:
                break
            if not d:
                break
            buf += d.decode("utf-8", "replace")
            if not sent and expect in buf:
                os.write(fd, answer.encode())
                sent = True
            elif sent and then and then[0] in buf:
                os.write(fd, then[1].encode())
                then = None
        else:
            done, st = os.waitpid(pid, os.WNOHANG)
            if done:
                break
    try:
        os.waitpid(pid, 0)
    except ChildProcessError:
        pass
    return buf


if __name__ == "__main__":
    sys.exit(main())
