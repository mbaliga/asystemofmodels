#!/usr/bin/env python3
"""Cross-lane Hyle vendor guard (stdlib only; run as `python3 -I tools/hyle/check_hyle.py`).

Checks every HYLE_VENDOR.json fragment in the repo:
  * schema == asom.hyle-vendor/1
  * every dest exists, lies under the fragment's own directory, hashes to sha256
  * mode is "verbatim", or "extracted" only for a file whose basename is Argb.kt
  * all fragments carry the same hyleCommit
  * no HyleTokens.kt / HyleTokens.swift / HyleTokens.qml / Hyle*.ttf / Hyle*.otf
    exists unless listed in a fragment (or in tools/hyle/legacy_unlisted.txt)
  * every listed .ttf has a LICENSE-NOTE.txt listed in the same directory
Options:
  --root DIR         repo root (default: two levels above this file)
  --against CHECKOUT for each verbatim entry, sha256(CHECKOUT/source) == entry sha256
  --require A,B      fragment paths (repo-relative) that must exist
                     (default: vendor/hyle/HYLE_VENDOR.json)
  --selftest         prove each failure fires on temp trees, and a clean tree passes
Exit status is nonzero on any failure, with one line per failure.
"""
import fnmatch
import hashlib
import json
import os
import shutil
import sys
import tempfile

SCHEMA = "asom.hyle-vendor/1"
FRAGMENT = "HYLE_VENDOR.json"
DEFAULT_REQUIRE = ["vendor/hyle/HYLE_VENDOR.json"]
LEGACY_FILE = "tools/hyle/legacy_unlisted.txt"
SKIP_DIRS = {".git", ".claude", "build", ".gradle", "node_modules", ".build",
             "DerivedData", "Pods", "__pycache__", ".idea", ".cxx"}
GUARDED_NAMES = ["HyleTokens.kt", "HyleTokens.swift", "HyleTokens.qml"]
GUARDED_GLOBS = ["Hyle*.ttf", "Hyle*.otf"]


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def walk(root):
    for dirpath, dirnames, filenames in os.walk(root):
        dirnames[:] = sorted(d for d in dirnames if d not in SKIP_DIRS)
        for name in sorted(filenames):
            yield os.path.relpath(os.path.join(dirpath, name), root).replace(os.sep, "/")


def is_guarded(rel):
    base = rel.rsplit("/", 1)[-1]
    lb = base.lower()
    if lb in [n.lower() for n in GUARDED_NAMES]:
        return True
    return any(fnmatch.fnmatch(lb, g.lower()) for g in GUARDED_GLOBS)


def read_legacy(root):
    path = os.path.join(root, LEGACY_FILE)
    out = set()
    if os.path.isfile(path):
        with open(path, encoding="utf-8") as fh:
            for line in fh:
                line = line.strip()
                if line and not line.startswith("#"):
                    out.add(line)
    return out


def check(root, against=None, require=None):
    """Return a list of failure strings (empty == pass)."""
    fails = []
    if require is None:
        require = DEFAULT_REQUIRE
    all_files = list(walk(root))
    fragments = [f for f in all_files if f.rsplit("/", 1)[-1] == FRAGMENT]
    for req in require:
        req = req.strip()
        if req and req not in fragments:
            fails.append("required fragment missing: %s" % req)

    listed = set()
    commits = {}
    ttf_dirs = {}      # dir -> set of ttf dests
    note_dirs = set()  # dirs that list a LICENSE-NOTE.txt
    for frag in fragments:
        fdir = frag.rsplit("/", 1)[0] if "/" in frag else ""
        try:
            with open(os.path.join(root, frag), encoding="utf-8") as fh:
                doc = json.load(fh)
        except (OSError, ValueError) as exc:
            fails.append("%s: unreadable JSON (%s)" % (frag, exc))
            continue
        if not isinstance(doc, dict) or doc.get("schema") != SCHEMA:
            fails.append("%s: schema is not %s" % (frag, SCHEMA))
            continue
        commit = doc.get("hyleCommit")
        if not isinstance(commit, str) or len(commit) != 40:
            fails.append("%s: hyleCommit missing or not a 40-hex commit" % frag)
        else:
            commits[frag] = commit
        entries = doc.get("files")
        if not isinstance(entries, list):
            fails.append("%s: files is not a list" % frag)
            continue
        for i, e in enumerate(entries):
            if not isinstance(e, dict):
                fails.append("%s: files[%d] is not an object" % (frag, i))
                continue
            dest = e.get("dest")
            sha = e.get("sha256")
            mode = e.get("mode")
            if not isinstance(dest, str) or not dest:
                fails.append("%s: files[%d] has no dest" % (frag, i))
                continue
            norm = os.path.normpath(dest).replace(os.sep, "/")
            # a dest is repo-relative, or relative to the fragment's own directory (a fragment that ships inside a
            # package, e.g. ubuntu-touch's click root); the second form resolves under the fragment by construction
            if fdir and not norm.startswith(fdir + "/") and not norm.startswith("..") and not os.path.isabs(norm):
                norm = fdir + "/" + norm
            under = (fdir == "" and not norm.startswith("../") and not os.path.isabs(norm)) or \
                    norm.startswith(fdir + "/")
            if norm.startswith("..") or not under:
                fails.append("%s: dest %s is outside the fragment's directory tree" % (frag, dest))
                continue
            listed.add(norm)
            if mode not in ("verbatim", "extracted"):
                fails.append("%s: %s has mode %r (must be verbatim or extracted)" % (frag, dest, mode))
            elif mode == "extracted" and norm.rsplit("/", 1)[-1] != "Argb.kt":
                fails.append("%s: %s is mode extracted, permitted only for Argb.kt" % (frag, dest))
            if not isinstance(sha, str) or len(sha) != 64 or sha != sha.lower() \
                    or any(c not in "0123456789abcdef" for c in sha):
                fails.append("%s: %s has an invalid sha256" % (frag, dest))
                continue
            full = os.path.join(root, norm)
            if not os.path.isfile(full):
                fails.append("%s: dest missing: %s" % (frag, dest))
                continue
            actual = sha256_file(full)
            if actual != sha:
                fails.append("%s: sha256 mismatch for %s (listed %s, actual %s)"
                             % (frag, dest, sha[:12], actual[:12]))
            base = norm.rsplit("/", 1)[-1]
            d = norm.rsplit("/", 1)[0] if "/" in norm else ""
            if base.lower().endswith(".ttf"):
                ttf_dirs.setdefault(d, set()).add(norm)
            if base == "LICENSE-NOTE.txt":
                note_dirs.add(d)
            if against is not None and mode == "verbatim":
                src = e.get("source")
                if not isinstance(src, str) or not src:
                    fails.append("%s: %s has no source for --against" % (frag, dest))
                else:
                    sp = os.path.join(against, src)
                    if not os.path.isfile(sp):
                        fails.append("upstream missing file: %s" % src)
                    elif sha256_file(sp) != sha:
                        fails.append("upstream differs from vendored entry: %s" % src)

    for d, ttfs in sorted(ttf_dirs.items()):
        if d not in note_dirs:
            fails.append("%s: .ttf listed without a LICENSE-NOTE.txt in the same directory" % d)

    if len(set(commits.values())) > 1:
        fails.append("hyleCommit differs across fragments: %s"
                     % ", ".join("%s=%s" % (k, v[:9]) for k, v in sorted(commits.items())))

    legacy = read_legacy(root)
    for rel in all_files:
        if is_guarded(rel) and rel not in listed and rel not in legacy:
            fails.append("unlisted Hyle copy (not in any HYLE_VENDOR.json): %s" % rel)
    return fails


# ---------------------------------------------------------------- selftest

def _write(root, rel, data):
    p = os.path.join(root, rel)
    os.makedirs(os.path.dirname(p), exist_ok=True)
    with open(p, "wb") as fh:
        fh.write(data)


def _build_clean(root):
    files = {
        "vendor/hyle/tokens/color.json": b'{"color":{}}\n',
        "vendor/hyle/fonts/F/HyleF-Regular.ttf": b"\x00\x01fakefont-bytes",
        "vendor/hyle/fonts/F/LICENSE-NOTE.txt": b"OFL note\n",
    }
    entries = []
    for dest, data in files.items():
        _write(root, dest, data)
        entries.append({"dest": dest, "source": "src/" + dest.split("/", 2)[2],
                        "sha256": hashlib.sha256(data).hexdigest(), "mode": "verbatim"})
    commit = "a" * 40
    _write(root, "vendor/hyle/HYLE_VENDOR.json", json.dumps(
        {"schema": SCHEMA, "hyleCommit": commit, "files": entries}).encode())
    return commit, entries


def _rewrite_fragment(root, mutate):
    p = os.path.join(root, "vendor/hyle/HYLE_VENDOR.json")
    with open(p) as fh:
        doc = json.load(fh)
    mutate(doc)
    with open(p, "w") as fh:
        json.dump(doc, fh)


def selftest():
    results = []
    extra_dirs = []

    def case(name, setup, expect_fail, needle=None, against_fn=None):
        tmp = tempfile.mkdtemp(prefix="hyle-selftest-")
        try:
            _build_clean(tmp)
            setup(tmp)
            against = against_fn(tmp) if against_fn else None
            fails = check(tmp, against=against)
            if expect_fail:
                ok = bool(fails) and (needle is None or any(needle in f for f in fails))
            else:
                ok = not fails
            results.append((name, ok, fails))
        finally:
            shutil.rmtree(tmp, ignore_errors=True)
            while extra_dirs:
                shutil.rmtree(extra_dirs.pop(), ignore_errors=True)

    def mutate_byte(rel):
        def f(root):
            p = os.path.join(root, rel)
            with open(p, "rb") as fh:
                b = bytearray(fh.read())
            b[-1] ^= 0x01
            with open(p, "wb") as fh:
                fh.write(b)
        return f

    def commit_mismatch(root):
        other = os.path.join(root, "other")
        os.makedirs(other)
        data = b"x"
        _write(root, "other/f.txt", data)
        _write(root, "other/HYLE_VENDOR.json", json.dumps({
            "schema": SCHEMA, "hyleCommit": "b" * 40,
            "files": [{"dest": "other/f.txt", "source": "f.txt",
                       "sha256": hashlib.sha256(data).hexdigest(), "mode": "verbatim"}]}).encode())

    def missing_note(root):
        os.remove(os.path.join(root, "vendor/hyle/fonts/F/LICENSE-NOTE.txt"))
        _rewrite_fragment(root, lambda d: d.__setitem__(
            "files", [e for e in d["files"] if not e["dest"].endswith("LICENSE-NOTE.txt")]))

    def bad_extracted(root):
        _rewrite_fragment(root, lambda d: d["files"][0].__setitem__("mode", "extracted"))

    def good_extracted(root):
        _write(root, "vendor/hyle/Argb.kt", b"typealias Argb = Long\n")
        _rewrite_fragment(root, lambda d: d["files"].append({
            "dest": "vendor/hyle/Argb.kt", "source": "Hyle.kt",
            "sha256": hashlib.sha256(b"typealias Argb = Long\n").hexdigest(), "mode": "extracted"}))

    def fragment_relative(root):
        _rewrite_fragment(root, lambda d: [e.__setitem__("dest", e["dest"].split("/", 2)[2]) for e in d["files"]])

    def unlisted(root):
        _write(root, "app/HyleTokens.kt", b"// copy\n")

    def unlisted_lower(root):
        _write(root, "app/src/main/res/font/hyle_grotesk_classic_regular.ttf", b"\x00fake")

    def legacy_allowed(root):
        _write(root, "app/HyleTokens.kt", b"// copy\n")
        _write(root, LEGACY_FILE, b"# legacy\napp/HyleTokens.kt\n")

    def make_upstream(root):
        up = root + "_upstream"
        extra_dirs.append(up)
        for dest in ["tokens/color.json", "fonts/F/HyleF-Regular.ttf", "fonts/F/LICENSE-NOTE.txt"]:
            with open(os.path.join(root, "vendor/hyle", dest.replace("tokens/", "tokens/")
                                   if dest.startswith("tokens") else dest), "rb") as fh:
                _write(up, "src/" + dest, fh.read())
        return up

    case("clean tree passes", lambda r: None, False)
    case("clean tree passes against matching upstream", lambda r: None, False,
         against_fn=lambda r: make_upstream(r))
    case("one-byte font mutation fails", mutate_byte("vendor/hyle/fonts/F/HyleF-Regular.ttf"),
         True, "sha256 mismatch")
    case("one-byte token mutation fails", mutate_byte("vendor/hyle/tokens/color.json"),
         True, "sha256 mismatch")
    case("unlisted HyleTokens.kt fails", unlisted, True, "unlisted Hyle copy")
    case("unlisted lowercase hyle_*.ttf fails", unlisted_lower, True, "unlisted Hyle copy")
    case("legacy allow-list accepts the unlisted copy", legacy_allowed, False)
    case("commit mismatch across fragments fails", commit_mismatch, True, "hyleCommit differs")
    case("missing LICENSE-NOTE fails", missing_note, True, "LICENSE-NOTE")
    case("extracted entry not named Argb.kt fails", bad_extracted, True, "extracted")
    case("extracted Argb.kt passes", good_extracted, False)
    case("fragment-relative dests pass", fragment_relative, False)

    def upstream_drift(root):
        pass

    def drifted_upstream(root):
        up = make_upstream(root)
        p = os.path.join(up, "src/tokens/color.json")
        with open(p, "ab") as fh:
            fh.write(b" ")
        return up
    case("--against detects upstream drift", upstream_drift, True, "upstream differs",
         against_fn=drifted_upstream)

    def missing_required(root):
        os.remove(os.path.join(root, "vendor/hyle/HYLE_VENDOR.json"))
    case("missing required fragment fails", missing_required, True, "required fragment missing")

    bad = 0
    for name, ok, fails in results:
        print("%s  %s" % ("PASS" if ok else "FAIL", name))
        if not ok:
            bad += 1
            for f in fails:
                print("      got: " + f)
    print("selftest: %d/%d passed" % (len(results) - bad, len(results)))
    return 0 if bad == 0 else 1


def main(argv):
    root = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", ".."))
    against = None
    require = None
    do_self = False
    i = 0
    while i < len(argv):
        a = argv[i]
        if a == "--selftest":
            do_self = True
        elif a == "--root" and i + 1 < len(argv):
            i += 1
            root = os.path.abspath(argv[i])
        elif a == "--against" and i + 1 < len(argv):
            i += 1
            against = argv[i]
        elif a == "--require" and i + 1 < len(argv):
            i += 1
            require = [x for x in argv[i].split(",") if x.strip()]
        else:
            print("usage: check_hyle.py [--selftest] [--root DIR] [--against CHECKOUT] [--require A,B]",
                  file=sys.stderr)
            return 2
        i += 1
    if do_self:
        return selftest()
    fails = check(root, against=against, require=require)
    for f in fails:
        print("FAIL: " + f)
    if fails:
        return 1
    n = sum(1 for _ in walk(root) if _.rsplit("/", 1)[-1] == FRAGMENT)
    print("check_hyle: OK (%d fragment(s)%s)" % (n, ", compared against upstream" if against else ""))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
