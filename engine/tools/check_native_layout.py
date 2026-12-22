#!/usr/bin/env python3
"""Checks that a staged native engine directory resolves its own libraries. Python 3 standard library only.

  python3 -I engine/tools/check_native_layout.py <stage dir>      (reads <stage dir>/native-manifest.json)
  python3 -I engine/tools/check_native_layout.py --selftest

  linux:   every library has RUNPATH (or RPATH) containing $ORIGIN                       (readelf -d)
  macos:   every library has an LC_RPATH of @loader_path and an install name @rpath/...  (otool -l, otool -D)
  windows: dumpbin /dependents (or llvm-objdump -p) is consistent with loadOrder
  all:     for every library in loadOrder, each of ITS dependencies that is one of our staged libraries comes EARLIER
           in loadOrder (System.load order: JDK LoadLibrary on Windows does not search the loading DLL's directory).
Fails closed: a tool that cannot read a file is a failure, never a pass.
"""
import json
import os
import re
import subprocess
import sys


def run(cmd):
    try:
        r = subprocess.run(cmd, capture_output=True, text=True)
    except OSError as e:
        return None, "cannot run %s: %s" % (cmd[0], e)
    if r.returncode != 0:
        return None, "%s failed: %s" % (" ".join(cmd), r.stderr.strip()[-300:])
    return r.stdout, ""


# ------------------------------------------------------------------ parsers (pure, unit-tested by --selftest)

def parse_readelf_dynamic(text):
    runpath, needed = [], []
    for line in text.splitlines():
        m = re.search(r"\((RUNPATH|RPATH)\)\s+Library (?:runpath|rpath): \[([^\]]*)\]", line)
        if m:
            runpath += m.group(2).split(":")
        m = re.search(r"\(NEEDED\)\s+Shared library: \[([^\]]*)\]", line)
        if m:
            needed.append(m.group(1))
    return runpath, needed


def parse_otool_rpaths(text):
    out, lines = [], text.splitlines()
    for i, line in enumerate(lines):
        if line.strip() == "cmd LC_RPATH":
            for nxt in lines[i + 1:i + 4]:
                m = re.match(r"\s*path (.+?) \(offset \d+\)", nxt)
                if m:
                    out.append(m.group(1))
                    break
    return out


def parse_otool_install_name(text):
    lines = [l.strip() for l in text.splitlines() if l.strip()]
    return lines[-1] if len(lines) >= 2 else None  # "otool -D" prints the file name, then the install name


def parse_otool_deps(text):
    deps = []
    for line in text.splitlines()[1:]:
        m = re.match(r"\s+(\S+) \(compatibility", line)
        if m:
            deps.append(os.path.basename(m.group(1)))
    return deps


def parse_dumpbin_dependents(text):
    deps, on = [], False
    for line in text.splitlines():
        if "Image has the following dependencies" in line:
            on = True
            continue
        if on:
            s = line.strip()
            if not s:
                if deps:
                    break
                continue
            if s.lower().endswith(".dll"):
                deps.append(s)
            elif s.startswith("Summary"):
                break
    return deps


def check_order(load_order, deps_by_lib, ours):
    """Each of a library's own-library dependencies must be loaded before it. Returns a list of problems."""
    problems = []
    pos = {n: i for i, n in enumerate(load_order)}
    ours_lower = {n.lower(): n for n in ours}
    for lib in load_order:
        for d in deps_by_lib.get(lib, []):
            dep = ours_lower.get(d.lower())
            if dep is None or dep == lib:
                continue
            if dep not in pos:
                problems.append("%s depends on %s which is staged but not in loadOrder" % (lib, dep))
            elif pos[dep] > pos[lib]:
                problems.append("%s depends on %s but loadOrder loads it later" % (lib, dep))
    return problems


def cxx_isolation_problems(os_name, arch, deps_by_lib, env=None):
    """linux-aarch64 libraries must carry their OWN hidden libstdc++/libgcc (CMake ASOM_CXX_ISOLATE, ERRATA ERR-ENG-15): a NEEDED
    libstdc++.so.6 / libgcc_s.so.1 there re-opens the process-wide GNU-unique std::locale::id merge with Skiko's exported
    libstdc++ that crashed the first model load (SIGSEGV in codecvt::do_unshift). ASOM_CXX_ISOLATE=0 in the environment is
    the explicit opt-out (the diagnostic build) and skips this check."""
    env = os.environ if env is None else env
    if os_name != "linux" or arch != "aarch64" or env.get("ASOM_CXX_ISOLATE") == "0":
        return []
    problems = []
    for lib, needed in deps_by_lib.items():
        for d in needed:
            if re.match(r"lib(stdc\+\+|gcc_s)\.so", d):
                problems.append("%s: NEEDED %s on linux-aarch64 (expected a static hidden C++ runtime, ASOM_CXX_ISOLATE)" % (lib, d))
    return problems


# ------------------------------------------------------------------ per-OS checks

def check_linux(stage, manifest):
    problems, deps = [], {}
    for f in manifest["files"]:
        out, err = run(["readelf", "-d", os.path.join(stage, f["name"])])
        if out is None:
            problems.append(err)
            continue
        runpath, needed = parse_readelf_dynamic(out)
        deps[f["name"]] = needed
        if not any(p == "$ORIGIN" or p.startswith("$ORIGIN/") for p in runpath):
            problems.append("%s: RUNPATH/RPATH %s does not contain $ORIGIN" % (f["name"], runpath))
    return problems, deps


def check_macos(stage, manifest):
    problems, deps = [], {}
    for f in manifest["files"]:
        path = os.path.join(stage, f["name"])
        out, err = run(["otool", "-l", path])
        if out is None:
            problems.append(err)
            continue
        rp = parse_otool_rpaths(out)
        d_out, d_err = run(["otool", "-L", path])
        d_out2, d_err2 = run(["otool", "-D", path])
        if d_out is None or d_out2 is None:
            problems.append(d_err or d_err2)
            continue
        deps[f["name"]] = parse_otool_deps(d_out)
        name = parse_otool_install_name(d_out2)
        if "@loader_path" not in rp:
            problems.append("%s: LC_RPATH %s does not contain @loader_path" % (f["name"], rp))
        if not (name or "").startswith("@rpath/"):
            problems.append("%s: install name %r is not @rpath/..." % (f["name"], name))
    return problems, deps


def check_windows(stage, manifest):
    problems, deps = [], {}
    for f in manifest["files"]:
        path = os.path.join(stage, f["name"])
        out, err = run(["dumpbin", "/nologo", "/dependents", path])
        if out is None:
            out, err2 = run(["llvm-objdump", "-p", path])
            if out is None:
                problems.append(err + " / " + err2)
                continue
            deps[f["name"]] = re.findall(r"DLL Name: (\S+)", out)
        else:
            deps[f["name"]] = parse_dumpbin_dependents(out)
    return problems, deps


def check_stage(stage, runner=None):
    with open(os.path.join(stage, "native-manifest.json")) as f:
        manifest = json.load(f)
    fn = {"linux": check_linux, "macos": check_macos, "windows": check_windows}[manifest["os"]]
    problems, deps = fn(stage, manifest)
    ours = [x["name"] for x in manifest["files"]]
    problems += check_order(manifest["loadOrder"], deps, ours)
    problems += cxx_isolation_problems(manifest["os"], manifest.get("arch"), deps)
    return problems, deps, manifest


def selftest():
    ok_elf = "0x1 (NEEDED)  Shared library: [libggml-base.so]\n0x1d (RUNPATH)  Library runpath: [$ORIGIN]\n"
    bad_elf = "0x1 (NEEDED)  Shared library: [libggml-base.so]\n"
    assert parse_readelf_dynamic(ok_elf) == (["$ORIGIN"], ["libggml-base.so"])
    assert parse_readelf_dynamic(bad_elf)[0] == []
    otool_l = "Load command 9\n          cmd LC_RPATH\n      cmdsize 32\n         path @loader_path (offset 12)\n"
    assert parse_otool_rpaths(otool_l) == ["@loader_path"]
    assert parse_otool_rpaths("cmd LC_ID_DYLIB\n") == []
    assert parse_otool_install_name("lib.dylib:\n@rpath/lib.dylib\n") == "@rpath/lib.dylib"
    assert parse_otool_install_name("lib.dylib:\n/abs/lib.dylib\n") == "/abs/lib.dylib"
    deps = parse_otool_deps("x:\n\t@rpath/libggml-base.dylib (compatibility version 0.0.0, current version 0.0.0)\n\t/usr/lib/libSystem.B.dylib (compatibility version 1.0.0)\n")
    assert deps == ["libggml-base.dylib", "libSystem.B.dylib"]
    dumpbin = "File Type: DLL\n\n  Image has the following dependencies:\n\n    ggml-base.dll\n    KERNEL32.dll\n\n  Summary\n"
    assert parse_dumpbin_dependents(dumpbin) == ["ggml-base.dll", "KERNEL32.dll"]
    ours = ["ggml-base.dll", "ggml.dll", "llama.dll"]
    good = check_order(["ggml-base.dll", "ggml.dll", "llama.dll"], {"ggml.dll": ["ggml-base.dll", "KERNEL32.dll"], "llama.dll": ["GGML.DLL"]}, ours)
    assert good == [], good
    wrong = check_order(["ggml.dll", "ggml-base.dll", "llama.dll"], {"ggml.dll": ["ggml-base.dll"]}, ours)
    assert wrong and "later" in wrong[0], wrong
    unlisted = check_order(["ggml.dll"], {"ggml.dll": ["llama.dll"]}, ours)
    assert unlisted and "not in loadOrder" in unlisted[0], unlisted
    shared = {"libllama.so": ["libggml.so", "libstdc++.so.6", "libm.so.6"], "libggml-base.so": ["libgcc_s.so.1"]}
    iso = cxx_isolation_problems("linux", "aarch64", shared, env={})
    assert len(iso) == 2 and "libstdc++.so.6" in iso[0], iso
    assert cxx_isolation_problems("linux", "aarch64", {"libllama.so": ["libggml.so", "libm.so.6"]}, env={}) == []
    assert cxx_isolation_problems("linux", "x86_64", shared, env={}) == []
    assert cxx_isolation_problems("macos", "aarch64", shared, env={}) == []
    assert cxx_isolation_problems("linux", "aarch64", shared, env={"ASOM_CXX_ISOLATE": "0"}) == []
    # fail-closed: a stage dir with a manifest naming an unreadable file is a problem on this OS
    import tempfile
    with tempfile.TemporaryDirectory() as td:
        with open(os.path.join(td, "native-manifest.json"), "w") as f:
            json.dump({"os": "linux", "files": [{"name": "libx.so", "sha256": "0" * 64}], "loadOrder": ["libx.so"]}, f)
        problems, _, _ = check_stage(td)
        assert problems, "unreadable library must fail closed"
    print("check_native_layout selftest OK (parsers x5, order checks x3, C++ isolation x5, fail-closed x1)")


def main(argv):
    if argv[:1] == ["--selftest"]:
        selftest()
        return 0
    if len(argv) != 1:
        print(__doc__, file=sys.stderr)
        return 2
    problems, deps, manifest = check_stage(argv[0])
    for lib in manifest["loadOrder"]:
        print("loadOrder %-28s deps(ours first): %s" % (lib, [d for d in deps.get(lib, []) if d.lower() in {x["name"].lower() for x in manifest["files"]}]))
    if problems:
        for p in problems:
            print("FAIL " + p)
        return 1
    print("OK   %s: %d libraries, library resolution (%s) and loadOrder consistent" % (argv[0], len(manifest["files"]), manifest["os"]))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
