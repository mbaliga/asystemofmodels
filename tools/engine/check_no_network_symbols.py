#!/usr/bin/env python3
"""Fail if a native binary imports network symbols (invariant 1: the engine never touches the network).

Usage:
  python3 -I tools/engine/check_no_network_symbols.py <binary-or-archive> [...]
  python3 -I tools/engine/check_no_network_symbols.py --nm-output <file> [...]      (text from nm / llvm-nm)
  python3 -I tools/engine/check_no_network_symbols.py --dumpbin-output <file> [...] (text from `dumpbin /imports`)
  python3 -I tools/engine/check_no_network_symbols.py --selftest

Forbidden imports: curl_*, SSL_*, getaddrinfo, connect, socket, WSAStartup (also gethostbyname).
For binaries the tool runs `nm --undefined-only` (falling back to `llvm-nm`); it fails CLOSED when no
symbol tool is found or the tool errors. Windows consumers capture `dumpbin /imports` (or `llvm-objdump -p`)
output and pass it with --dumpbin-output.
"""
import re
import shutil
import subprocess
import sys

FORBIDDEN = re.compile(r"^(curl_.*|SSL_.*|getaddrinfo|connect|socket|WSAStartup|gethostbyname)$")
NM_LINE = re.compile(r"^\s*(?:[0-9a-fA-F]+\s+)?([A-Za-z?-])\s+(\S+)\s*$")
TOKEN = re.compile(r"[A-Za-z_][A-Za-z0-9_$.@]*")


def normalise(sym):
    sym = sym.split("@", 1)[0]          # GLIBC version suffix / @plt
    if sym.startswith("__imp_"):
        sym = sym[len("__imp_"):]
    if sym.startswith("_") and not sym.startswith("__"):
        sym = sym[1:]                    # Mach-O leading underscore
    return sym


def scan_nm(text):
    """Symbols that are undefined (type U/u/w/v) in nm output; bare names count as undefined."""
    hits = []
    for line in text.splitlines():
        m = NM_LINE.match(line)
        if m:
            kind, name = m.group(1), m.group(2)
            if kind not in "UuwvC?-":
                continue
        else:
            name = line.strip()
            if not name or " " in name:
                continue
        if FORBIDDEN.match(normalise(name)):
            hits.append(name)
    return hits


def scan_dumpbin(text):
    hits = []
    for tok in TOKEN.findall(text):
        if FORBIDDEN.match(normalise(tok)):
            hits.append(tok)
    return hits


def nm_of(path):
    for tool in ("nm", "llvm-nm"):
        exe = shutil.which(tool)
        if not exe:
            continue
        # ELF shared objects/executables need -D (dynamic table); archives and Mach-O use the plain forms.
        for flags in (["-D", "--undefined-only"], ["--undefined-only"], ["-u"]):
            r = subprocess.run([exe] + flags + [path], capture_output=True, text=True)
            # A real binary always imports something (libc); empty output means "could not read", fail closed.
            if r.returncode == 0 and r.stdout.strip():
                return r.stdout
    return None


def selftest():
    clean = "                 U memcpy@GLIBC_2.14\n                 U pthread_create@GLIBC_2.34\n0000000000001000 T llama_init\n"
    assert scan_nm(clean) == []
    bad = {
        "getaddrinfo": "                 U getaddrinfo@GLIBC_2.2.5\n",
        "curl": "                 U curl_easy_init\n",
        "ssl": "                 U SSL_new\n",
        "connect": "                 U connect@GLIBC_2.2.5\n",
        "socket": "                 U socket@GLIBC_2.2.5\n",
        "macho underscore": "                 U _connect\n",
        "weak": "                 w socket\n",
        "bare list": "memcpy\nWSAStartup\n",
    }
    for name, text in bad.items():
        assert scan_nm(text), "undetected: " + name
    # A DEFINED symbol with a forbidden name is not an import.
    assert scan_nm("0000000000001000 T connect\n") == []
    # Names that merely contain a forbidden word are fine.
    assert scan_nm("                 U connect_timeout_cb\n                 U socketpair_like\n") == []
    dump = "    KERNEL32.dll\n      1A2 GetProcAddress\n    WS2_32.dll\n      73 WSAStartup\n"
    assert scan_dumpbin(dump) == ["WSAStartup"]
    assert scan_dumpbin("    KERNEL32.dll\n      1A2 GetProcAddress\n") == []
    # Fail closed: a missing file cannot pass.
    assert main(["/nonexistent/binary"]) == 1
    print("check_no_network_symbols selftest OK (%d detection controls, 3 clean controls)" % (len(bad) + 2))


def main(argv):
    if argv[:1] == ["--selftest"]:
        selftest()
        return 0
    if not argv:
        print(__doc__, file=sys.stderr)
        return 2
    mode = "bin"
    failed = False
    i = 0
    while i < len(argv):
        a = argv[i]
        if a == "--nm-output":
            mode = "nm"; i += 1; continue
        if a == "--dumpbin-output":
            mode = "dumpbin"; i += 1; continue
        if mode == "bin":
            text = nm_of(a)
            if text is None:
                print("FAIL (closed): no usable nm/llvm-nm for %s" % a, file=sys.stderr)
                failed = True
                i += 1
                continue
            hits = scan_nm(text)
        else:
            try:
                text = open(a).read()
            except OSError as e:
                print("FAIL (closed): cannot read %s: %s" % (a, e), file=sys.stderr)
                failed = True
                i += 1
                continue
            hits = scan_nm(text) if mode == "nm" else scan_dumpbin(text)
        if hits:
            print("FAIL %s imports network symbols: %s" % (a, sorted(set(hits))))
            failed = True
        else:
            print("OK   %s: no network symbol imports" % a)
        i += 1
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
