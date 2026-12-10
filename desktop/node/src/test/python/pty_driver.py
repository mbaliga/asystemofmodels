#!/usr/bin/env python3
"""Runs a command with a real pseudo-terminal as its controlling terminal and lets a test drive it line by line (TEST ONLY).

usage: pty_driver.py [--chown-tty UID] -- cmd arg...

stdin  (one command per line):   SEND <json string>        write the string to the terminal
                                  EXPECT <seconds> <regex>   wait until the output (since the last match) matches
                                  DUMP                       print everything seen so far
                                  KILL                       SIGKILL the child
                                  WAIT <seconds>             wait for the child to exit
stdout (one JSON object per line): {"ev":"match","text":..,"groups":[..]} | {"ev":"timeout","buf":..} | {"ev":"exit","code":n,"out":..} | {"ev":"dump","out":..}

T17(g) limit, stated: this is a same-uid pty allocator. It is exactly what the daemon's tty check cannot tell from a human at a terminal; it proves that an interactive
terminal of the calling process is verified, not that a person typed. The daemon-side tests (no tty, non-tty descriptor) are what the check REFUSES.
"""
import json, os, pty, re, select, signal, sys, time


def main():
    argv = sys.argv[1:]
    chown = None
    if argv and argv[0] == "--chown-tty":
        chown = int(argv[1])
        argv = argv[2:]
    if argv and argv[0] == "--":
        argv = argv[1:]
    pid, fd = pty.fork()
    if pid == 0:
        if chown is not None:
            os.chown(os.ttyname(0), chown, chown)
        os.execvp(argv[0], argv)
    buf = ""
    pos = 0
    status = None

    def pump(timeout):
        nonlocal buf
        r, _, _ = select.select([fd], [], [], timeout)
        if r:
            try:
                data = os.read(fd, 65536)
            except OSError:
                data = b""
            if not data:
                return False
            buf += data.decode("utf-8", "replace")
        return True

    def reap():
        nonlocal status
        if status is None:
            p, st = os.waitpid(pid, os.WNOHANG)
            if p:
                status = os.waitstatus_to_exitcode(st)
        return status

    def emit(o):
        sys.stdout.write(json.dumps(o) + "\n")
        sys.stdout.flush()

    for line in sys.stdin:
        line = line.rstrip("\n")
        cmd, _, rest = line.partition(" ")
        if cmd == "SEND":
            os.write(fd, json.loads(rest).encode())
        elif cmd == "EXPECT":
            secs, _, rx = rest.partition(" ")
            end = time.time() + float(secs)
            pat = re.compile(rx, re.S)
            found = None
            while time.time() < end:
                m = pat.search(buf, pos)
                if m:
                    found = m
                    break
                if not pump(0.1) and reap() is not None:
                    m = pat.search(buf, pos)
                    if m:
                        found = m
                    break
            if found:
                pos = found.end()
                emit({"ev": "match", "text": found.group(0), "groups": list(found.groups())})
            else:
                emit({"ev": "timeout", "buf": buf[pos:]})
        elif cmd == "DUMP":
            emit({"ev": "dump", "out": buf})
        elif cmd == "KILL":
            os.kill(pid, signal.SIGKILL)
        elif cmd == "WAIT":
            end = time.time() + float(rest or "30")
            while time.time() < end and reap() is None:
                pump(0.1)
            while pump(0.05):
                pass
            emit({"ev": "exit", "code": reap(), "out": buf})
            return
    # stdin closed: wait for the child
    end = time.time() + 5
    while time.time() < end and reap() is None:
        pump(0.1)
    emit({"ev": "exit", "code": reap(), "out": buf})


main()
