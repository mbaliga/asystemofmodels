#!/usr/bin/env python3
"""Checks a directory of staged llama.cpp libraries (engine/build/native/linux-aarch64, runtime/stage/engine, or lib/<triplet>/asom-engine
inside a click) the way the Ubuntu Touch plugin and the node check it at run time (S2, s2-ubuntu-touch):

    check_engine_tree.py <dir> [--arch aarch64|x86_64]

  * native-manifest.json parses, has schema asom.engine-native/1, and lists plain file names with a 64-hex sha256 each;
  * every listed file exists, is a regular file (no symbolic link) and matches its sha256; no other .so sits in the directory
    (the dynamic loader could pick it up through RUNPATH $ORIGIN);
  * every loadOrder entry is a listed file, and libasom_engine.so is in it;
  * every listed .so carries RUNPATH (or RPATH) containing $ORIGIN (readelf -d), so the libraries find each other next to themselves
    and nothing outside the directory (the asserted fact of engine/README.md "Library resolution");
  * with --arch: every .so is an ELF of that machine (readelf -h): aarch64 for the phone;
  * at least one ggml CPU backend library is listed (libggml-cpu-*.so, the DL variants, or libggml-cpu.so).

Needs readelf (binutils; the host readelf reads aarch64 objects). Standard library only. Exit 0 when everything passes."""
import hashlib
import json
import os
import re
import subprocess
import sys

MACHINES = {"aarch64": "AArch64", "x86_64": "Advanced Micro Devices X86-64"}


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()


def readelf(args, path):
    return subprocess.run(["readelf"] + args + [path], capture_output=True, text=True, check=True).stdout


def check(directory, arch=None):
    """Returns (problems, summary lines)."""
    bad, info = [], []
    manifest_path = os.path.join(directory, "native-manifest.json")
    if not os.path.isfile(manifest_path):
        return [f"{manifest_path} is missing"], info
    try:
        manifest = json.load(open(manifest_path, encoding="utf-8"))
    except ValueError as e:
        return [f"native-manifest.json is not JSON: {e}"], info
    if manifest.get("schema") != "asom.engine-native/1":
        bad.append(f"manifest schema is {manifest.get('schema')!r}")
    files = manifest.get("files") or []
    order = manifest.get("loadOrder") or []
    if not files or not order:
        bad.append("manifest has no files or no loadOrder")
    names = []
    for f in files:
        n, s = f.get("name", ""), f.get("sha256", "")
        if not n or "/" in n or "\\" in n or ".." in n or not re.fullmatch(r"[0-9a-f]{64}", s):
            bad.append(f"manifest entry {f!r} is not a plain name with a sha256")
            continue
        names.append(n)
        p = os.path.join(directory, n)
        if os.path.islink(p) or not os.path.isfile(p):
            bad.append(f"{n}: missing or a symbolic link")
        elif sha256(p) != s:
            bad.append(f"{n}: sha256 differs from native-manifest.json")
    for n in order:
        if n not in names:
            bad.append(f"loadOrder entry {n} is not a listed file")
    if "libasom_engine.so" not in order:
        bad.append("libasom_engine.so is not in loadOrder")
    present = sorted(n for n in os.listdir(directory) if re.fullmatch(r"lib.*\.so(\..*)?", n))
    for n in present:
        if n not in names:
            bad.append(f"{n} is in the directory but not in native-manifest.json")
    if not any(re.fullmatch(r"libggml-cpu(-.+)?\.so", n) for n in names):
        bad.append("no ggml CPU backend library is listed")
    runpaths = 0
    for n in names:
        p = os.path.join(directory, n)
        if not n.endswith(".so") or not os.path.isfile(p):
            continue
        try:
            dyn = readelf(["-d"], p)
            hdr = readelf(["-h"], p)
        except (OSError, subprocess.CalledProcessError) as e:
            bad.append(f"{n}: readelf failed: {e}")
            continue
        m = re.search(r"\((?:RUNPATH|RPATH)\)\s+Library (?:runpath|rpath): \[([^\]]*)\]", dyn)
        if not m or "$ORIGIN" not in m.group(1).split(":"):
            bad.append(f"{n}: no RUNPATH/RPATH containing $ORIGIN (got {m.group(1) if m else 'none'})")
        else:
            runpaths += 1
        if arch:
            machine = re.search(r"Machine:\s+(.+)", hdr)
            if not machine or machine.group(1).strip() != MACHINES[arch]:
                bad.append(f"{n}: ELF machine is {machine.group(1).strip() if machine else '?'}, expected {MACHINES[arch]}")
    info.append(f"engine tree {directory}: {len(names)} files in native-manifest.json, loadOrder {order}")
    info.append(f"RUNPATH contains $ORIGIN on {runpaths} libraries" + (f", ELF machine {MACHINES[arch]}" if arch else ""))
    info.append(f"lock commit {manifest.get('lockCommit', '?')[:12]}, profile {manifest.get('profile', '?')}, backendDl {manifest.get('backendDl')}")
    return bad, info


def main(argv):
    args = [a for a in argv[1:] if not a.startswith("--")]
    arch = None
    if "--arch" in argv:
        arch = argv[argv.index("--arch") + 1]
        args = [a for a in args if a != arch]
        if arch not in MACHINES:
            print(__doc__)
            return 2
    if len(args) != 1:
        print(__doc__)
        return 2
    bad, info = check(args[0], arch)
    for line in info:
        print(line)
    for b in bad:
        print("VIOLATION: " + b)
    print("check_engine_tree: " + ("FAILED" if bad else "OK"))
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
