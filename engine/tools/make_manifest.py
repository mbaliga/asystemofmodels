#!/usr/bin/env python3
"""Stage the native build output and write native-manifest.json. Python 3 standard library only.

  python3 -I engine/tools/make_manifest.py --build-dir <cmake build dir> --stage-dir <dir> --os linux|windows|macos \
        --arch x86_64|aarch64 [--compiler-note TEXT]
  python3 -I engine/tools/make_manifest.py --selftest

Reads <build-dir>/asom-build-info.json (written by engine/native/CMakeLists.txt), copies every .so/.dylib/.dll from
<build-dir>/out into <stage-dir> (wiping it first) and writes <stage-dir>/native-manifest.json:
  {schema, lockCommit, lockTree, os, arch, profile, files:[{name, sha256}], loadOrder, backendDl, cmakeOptions, compiler}
Called by build_native.sh and build_native.ps1; other packages call those two scripts, not this one.
"""
import hashlib
import json
import os
import re
import shutil
import sys
import tempfile

SCHEMA = "asom.engine-native/1"
LIB_RE = re.compile(r"\.(so|dylib|dll)$")


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def build_manifest(info, names, digests, os_name, arch, compiler_note=""):
    order = list(info["loadOrder"])
    missing = [n for n in order if n not in names]
    if missing:
        raise SystemExit("make_manifest: loadOrder names files that were not built: %s" % missing)
    if "asom_engine" not in " ".join(order):
        raise SystemExit("make_manifest: loadOrder has no asom_engine library")
    compiler = info.get("compiler", "")
    if compiler_note:
        compiler = (compiler + " " + compiler_note).strip()
    return {
        "schema": SCHEMA,
        "lockCommit": info["llamaCommit"],
        "lockTree": info["llamaTree"],
        "os": os_name,
        "arch": arch,
        "profile": info["profile"],
        "files": [{"name": n, "sha256": digests[n]} for n in sorted(names)],
        "loadOrder": order,
        "backendDl": bool(info["backendDl"]),
        "cmakeOptions": list(info["cmakeOptions"]),
        "compiler": compiler,
    }


def stage(build_dir, stage_dir, os_name, arch, compiler_note=""):
    with open(os.path.join(build_dir, "asom-build-info.json")) as f:
        info = json.load(f)
    out = os.path.join(build_dir, "out")
    names = sorted(n for n in os.listdir(out) if LIB_RE.search(n) and os.path.isfile(os.path.join(out, n)))
    if not names:
        raise SystemExit("make_manifest: no libraries in %s" % out)
    if os.path.isdir(stage_dir):
        shutil.rmtree(stage_dir)
    os.makedirs(stage_dir)
    digests = {}
    for n in names:
        if os.path.islink(os.path.join(out, n)):
            raise SystemExit("make_manifest: %s is a symlink; the build must produce plain files" % n)
        shutil.copy2(os.path.join(out, n), os.path.join(stage_dir, n))
        digests[n] = sha256(os.path.join(stage_dir, n))
    manifest = build_manifest(info, names, digests, os_name, arch, compiler_note)
    with open(os.path.join(stage_dir, "native-manifest.json"), "w") as f:
        json.dump(manifest, f, indent=2, sort_keys=False)
        f.write("\n")
    return manifest


def selftest():
    with tempfile.TemporaryDirectory() as td:
        out = os.path.join(td, "b", "out")
        os.makedirs(out)
        for n in ("libggml-base.so", "libllama.so", "libasom_engine.so", "libggml-cpu-x64.so", "readme.txt"):
            with open(os.path.join(out, n), "wb") as f:
                f.write(n.encode())
        info = {"profile": "dl", "llamaCommit": "c" * 40, "llamaTree": "t" * 40, "backendDl": True,
                "loadOrder": ["libggml-base.so", "libllama.so", "libasom_engine.so"], "cmakeOptions": ["-DX=1"], "compiler": "GNU 1"}
        with open(os.path.join(td, "b", "asom-build-info.json"), "w") as f:
            json.dump(info, f)
        m = stage(os.path.join(td, "b"), os.path.join(td, "s"), "linux", "x86_64")
        assert [x["name"] for x in m["files"]] == ["libasom_engine.so", "libggml-base.so", "libggml-cpu-x64.so", "libllama.so"]
        assert m["files"][0]["sha256"] == hashlib.sha256(b"libasom_engine.so").hexdigest()
        assert m["loadOrder"] == info["loadOrder"] and m["backendDl"] is True and m["os"] == "linux"
        assert os.path.isfile(os.path.join(td, "s", "native-manifest.json"))
        assert not os.path.exists(os.path.join(td, "s", "readme.txt"))
        # negative controls: a loadOrder entry that was not built; a symlink in the output
        info["loadOrder"].append("libghost.so")
        with open(os.path.join(td, "b", "asom-build-info.json"), "w") as f:
            json.dump(info, f)
        try:
            stage(os.path.join(td, "b"), os.path.join(td, "s2"), "linux", "x86_64")
        except SystemExit as e:
            assert "libghost.so" in str(e)
        else:
            raise AssertionError("missing loadOrder file accepted")
        info["loadOrder"].pop()
        with open(os.path.join(td, "b", "asom-build-info.json"), "w") as f:
            json.dump(info, f)
        if hasattr(os, "symlink"):
            os.symlink("libllama.so", os.path.join(out, "libsym.so"))
            try:
                stage(os.path.join(td, "b"), os.path.join(td, "s3"), "linux", "x86_64")
            except SystemExit as e:
                assert "symlink" in str(e)
            else:
                raise AssertionError("symlink accepted")
    print("make_manifest selftest OK")


def main(argv):
    if argv[:1] == ["--selftest"]:
        selftest()
        return 0
    args = {}
    i = 0
    while i < len(argv):
        if argv[i].startswith("--") and i + 1 < len(argv):
            args[argv[i][2:]] = argv[i + 1]
            i += 2
        else:
            print(__doc__, file=sys.stderr)
            return 2
    for k in ("build-dir", "stage-dir", "os", "arch"):
        if k not in args:
            print("missing --%s" % k, file=sys.stderr)
            return 2
    m = stage(args["build-dir"], args["stage-dir"], args["os"], args["arch"], args.get("compiler-note", ""))
    print("staged %d files in %s (profile %s, backendDl %s)" % (len(m["files"]), args["stage-dir"], m["profile"], m["backendDl"]))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
