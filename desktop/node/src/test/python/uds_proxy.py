#!/usr/bin/env python3
"""A recording proxy between the CLI and the daemon (TEST ONLY): it listens on <listen>, connects every client to <target>, forwards bytes and SCM_RIGHTS descriptors both
ways unchanged, and appends everything that crossed to <log> (direction, then the bytes in hex and as text). It then runs the CLI (the command after `--`) as its own child,
so the CLI and the proxy share one controlling terminal and the daemon's tty check sees the proxy's pid on the CLI's terminal.

usage: uds_proxy.py <listen> <target> <log> -- cmd arg...
"""
import array, os, select, socket, subprocess, sys

listen, target, log = sys.argv[1], sys.argv[2], sys.argv[3]
cmd = sys.argv[5:]
os.makedirs(os.path.dirname(listen), exist_ok=True)
try:
    os.unlink(listen)
except FileNotFoundError:
    pass
srv = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
srv.bind(listen)
os.chmod(listen, 0o600)
srv.listen(4)
lf = open(log, "ab", buffering=0)


def note(direction, data, nfds=0):
    lf.write(("%s %d bytes %d fds hex=%s text=%s\n" % (direction, len(data), nfds, data.hex(), data.decode("utf-8", "replace").replace("\n", "\\n"))).encode())


child = subprocess.Popen(cmd)
srv.settimeout(0.2)
clients = []
while child.poll() is None:
    try:
        c, _ = srv.accept()
    except socket.timeout:
        continue
    s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    s.connect(target)
    pairs = {c: ("cli->node", s), s: ("node->cli", c)}
    open_ = True
    while open_ and child.poll() is None:
        r, _, _ = select.select(list(pairs), [], [], 0.2)
        for sock in r:
            name, other = pairs[sock]
            data, fds, _, _ = socket.recv_fds(sock, 65536, 4)
            note(name, data, len(fds))
            if not data and not fds:
                open_ = False
                break
            if fds:
                socket.send_fds(other, [data or b"T"], fds)
                for f in fds:
                    os.close(f)
            else:
                other.sendall(data)
    c.close(); s.close()
sys.exit(child.wait())
