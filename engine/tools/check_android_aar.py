#!/usr/bin/env python3
"""Checks an :engine:android AAR. Python 3 standard library only.

  python3 -I engine/tools/check_android_aar.py <aar> --abis arm64-v8a,armeabi-v7a[,x86_64] --ndk-bin <dir with llvm-readelf, llvm-nm>
  python3 -I engine/tools/check_android_aar.py --selftest

For every expected ABI:
  - jni/<abi>/ holds libasom_engine.so, libllama.so, libggml.so, libggml-base.so (+ libc++_shared.so); the static ABI
    (armeabi-v7a) holds libasom_engine.so (+ libc++_shared.so) only, llama.cpp being linked into it;
  - arm64-v8a and x86_64 are the DL ABIs: they MUST also carry the libggml-cpu-* variants (arm64: libggml-cpu-android_armv8.0_1.so);
    armeabi-v7a is the static baseline: it must NOT carry any;
  - arm64-v8a and x86_64: EVERY .so has all LOAD segments aligned to >= 0x4000 (16 KB pages); armeabi-v7a is only reported;
  - no network symbols (tools/engine/check_no_network_symbols.py on every .so);
  - the AAR manifest declares no <uses-permission>.
Fails closed: a tool that cannot read a library fails the check.
"""
import os
import re
import subprocess
import sys
import tempfile
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
NETSYM = os.path.join(HERE, "..", "..", "tools", "engine", "check_no_network_symbols.py")
DL_ABIS = {"arm64-v8a", "x86_64"}
CORE = ["libasom_engine.so", "libllama.so", "libggml.so", "libggml-base.so"]  # DL ABIs: separate shared libraries
STATIC_CORE = ["libasom_engine.so"]  # armeabi-v7a: llama.cpp and ggml are linked statically into asom_engine


def load_aligns(readelf_text):
    """p_align of every LOAD program header in `llvm-readelf -l` output."""
    out = []
    for line in readelf_text.splitlines():
        t = line.split()
        if t and t[0] == "LOAD":
            m = re.search(r"0x[0-9a-fA-F]+$", line.strip())
            if m:
                out.append(int(m.group(0), 16))
    return out


def check_listing(abi, names):
    """names: the .so file names under jni/<abi>/. Returns problems."""
    problems = []
    for n in (CORE if abi in DL_ABIS else STATIC_CORE):
        if n not in names:
            problems.append("%s: missing %s" % (abi, n))
    if "libc++_shared.so" not in names:
        problems.append("%s: missing libc++_shared.so" % abi)
    variants = sorted(n for n in names if n.startswith("libggml-cpu-"))
    if abi in DL_ABIS:
        if abi == "arm64-v8a" and "libggml-cpu-android_armv8.0_1.so" not in variants:
            problems.append("%s: DL ABI is missing the baseline variant libggml-cpu-android_armv8.0_1.so (found %s)" % (abi, variants))
        if len(variants) < 5:
            problems.append("%s: DL ABI carries only %d libggml-cpu-* variants: %s" % (abi, len(variants), variants))
    elif variants:
        problems.append("%s: static ABI must not carry libggml-cpu-* (found %s)" % (abi, variants))
    return problems


def run(cmd):
    r = subprocess.run(cmd, capture_output=True, text=True)
    return r.returncode, r.stdout, r.stderr


def main(argv):
    if argv[:1] == ["--selftest"]:
        return selftest()
    if not argv:
        print(__doc__, file=sys.stderr)
        return 2
    aar, abis, ndk_bin = argv[0], None, None
    i = 1
    while i < len(argv):
        if argv[i] == "--abis":
            abis = argv[i + 1].split(","); i += 2
        elif argv[i] == "--ndk-bin":
            ndk_bin = argv[i + 1]; i += 2
        else:
            print(__doc__, file=sys.stderr)
            return 2
    if not abis or not ndk_bin:
        print(__doc__, file=sys.stderr)
        return 2
    readelf = os.path.join(ndk_bin, "llvm-readelf")
    env = dict(os.environ, PATH=ndk_bin + os.pathsep + os.environ.get("PATH", ""))
    problems = []
    with zipfile.ZipFile(aar) as z, tempfile.TemporaryDirectory() as td:
        manifest = z.read("AndroidManifest.xml").decode("utf-8", "replace")
        if "uses-permission" in manifest:
            problems.append("AAR manifest declares a permission")
        print("manifest: no <uses-permission>" if "uses-permission" not in manifest else "manifest: HAS a permission")
        for abi in abis:
            entries = [n for n in z.namelist() if n.startswith("jni/%s/" % abi) and n.endswith(".so")]
            names = [os.path.basename(n) for n in entries]
            print("%s: %d libraries: %s" % (abi, len(names), ", ".join(sorted(names))))
            problems += check_listing(abi, names)
            extracted = []
            for n in entries:
                dest = os.path.join(td, abi, os.path.basename(n))
                os.makedirs(os.path.dirname(dest), exist_ok=True)
                with open(dest, "wb") as f:
                    f.write(z.read(n))
                extracted.append(dest)
            for p in extracted:
                code, out, err = run([readelf, "-l", p])
                if code != 0:
                    problems.append("%s: llvm-readelf failed: %s" % (os.path.basename(p), err.strip()[-200:]))
                    continue
                aligns = load_aligns(out)
                ok = bool(aligns) and all(a >= 0x4000 for a in aligns)
                print("  %-44s LOAD align %s%s" % (os.path.basename(p), ",".join(hex(a) for a in aligns), "" if ok else "   (< 0x4000)"))
                if abi in DL_ABIS and not ok:
                    problems.append("%s/%s: LOAD alignment %s is below 0x4000 (16 KB)" % (abi, os.path.basename(p), [hex(a) for a in aligns]))
            if extracted:
                r = subprocess.run([sys.executable, "-I", NETSYM] + extracted, capture_output=True, text=True, env=env)
                print(r.stdout.strip().replace(td + os.sep, ""))
                if r.returncode != 0:
                    problems.append("%s: network symbol check failed: %s" % (abi, (r.stdout + r.stderr).strip()[-300:]))
    if problems:
        for p in problems:
            print("FAIL " + p)
        return 1
    print("OK   %s: ABIs %s present with the expected libraries, 16 KB LOAD alignment on the 64-bit ABIs, no network symbols, no permission" % (aar, abis))
    return 0


def selftest():
    good = ["libasom_engine.so", "libllama.so", "libggml.so", "libggml-base.so", "libc++_shared.so"] + \
        ["libggml-cpu-android_armv8.0_1.so"] + ["libggml-cpu-android_armv8.2_%d.so" % i for i in range(1, 5)] + ["libggml-cpu-android_armv9.2_1.so"]
    assert check_listing("arm64-v8a", good) == []
    assert check_listing("armeabi-v7a", ["libasom_engine.so", "libc++_shared.so"]) == []
    assert check_listing("armeabi-v7a", ["libc++_shared.so"])  # the engine library itself is missing
    assert check_listing("armeabi-v7a", good)  # static ABI with variants
    assert check_listing("arm64-v8a", good[:5])  # DL ABI without variants
    assert check_listing("arm64-v8a", [n for n in good if n != "libllama.so"])
    assert check_listing("arm64-v8a", [n for n in good if n != "libggml-cpu-android_armv8.0_1.so"])
    text = "  Type Offset VirtAddr PhysAddr FileSiz MemSiz Flg Align\n  LOAD 0x000000 0x0 0x0 0x1000 0x1000 R 0x4000\n  LOAD 0x004000 0x4000 0x4000 0x9000 0x9000 R E 0x4000\n  DYNAMIC 0x1 0x1 0x1 0x1 0x1 RW 0x8\n"
    assert load_aligns(text) == [0x4000, 0x4000]
    assert load_aligns(text.replace("0x4000\n  LOAD 0x004000", "0x1000\n  LOAD 0x004000"))[0] == 0x1000
    print("check_android_aar selftest OK (7 listing controls, 2 alignment parsers)")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
