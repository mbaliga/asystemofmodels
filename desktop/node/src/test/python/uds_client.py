#!/usr/bin/env python3
"""A raw control-socket client for tests (TEST ONLY): no JVM, no CLI, no controlling-terminal logic. It speaks the frame protocol by hand.

usage: uds_client.py <socket> <mode> '<request json>'
modes: frame   no preamble at all (the S2 client): the first byte on the wire is a frame length byte
       none    preamble 'N' (no terminal)
       devnull preamble 'T' carrying an open /dev/null (a character device that is not a terminal)
       pipe    preamble 'T' carrying a pipe end (not a character device)
       file    preamble 'T' carrying a regular file
       two     preamble 'T' carrying TWO descriptors
       three   preamble 'T' carrying THREE descriptors
       bare    preamble 'T' with no descriptor
Run it under `setsid`, with stdin /dev/null, to have no controlling terminal. Prints every response frame as one JSON line.
"""
import json, os, socket, struct, sys


def read_frame(s):
    h = b""
    while len(h) < 4:
        c = s.recv(4 - len(h))
        if not c:
            return None
        h += c
    n = struct.unpack(">I", h)[0]
    b = b""
    while len(b) < n:
        c = s.recv(n - len(b))
        if not c:
            return None
        b += c
    return b.decode()


def main():
    path, mode, req = sys.argv[1], sys.argv[2], sys.argv[3]
    s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    s.connect(path)
    if mode == "none":
        s.send(b"N")
    elif mode == "bare":
        s.send(b"T")
    elif mode in ("devnull", "pipe", "file", "two", "three"):
        fds = []
        if mode == "devnull":
            fds = [os.open("/dev/null", os.O_RDWR)]
        elif mode == "pipe":
            fds = [os.pipe()[1]]
        elif mode == "file":
            fds = [os.open(__file__, os.O_RDONLY)]
        else:
            fds = [os.open("/dev/null", os.O_RDWR) for _ in range(3 if mode == "three" else 2)]
        socket.send_fds(s, [b"T"], fds)
    body = req.encode()
    try:
        s.sendall(struct.pack(">I", len(body)) + body)
    except OSError:
        pass
    while True:
        f = read_frame(s)
        if f is None:
            break
        print(f, flush=True)
        o = json.loads(f)
        if not o.get("ok") or (o.get("result") or {}).get("more") is not True:
            break


main()
