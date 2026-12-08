#!/usr/bin/env python3
"""Font lock for the Ubuntu Touch app (standard library only; evidence level E0).

Checks, against HYLE_VENDOR.json (schema asom.hyle-vendor/1):
  * the schema and the Hyle commit are the expected ones, every entry has mode "verbatim";
  * every listed file exists and its sha256 equals the listed one (the vendored files were never edited);
  * every TTF under assets/fonts/hyle is listed (no unlisted font) and has LICENSE-NOTE.txt beside it;
  * the licence text shown by qml/AboutPage.qml equals LICENSE-NOTE.txt (whitespace-normalised) and says the SIL Open Font License,
    and its appVersion equals the version of manifest.json.in.

`--selftest` runs negative controls on a throw-away copy (a one-byte mutation, a missing note, an unlisted font, a drifted licence
text, a wrong version, a wrong commit) and a positive control; each must behave as stated. Exit 1 on any violation."""
import hashlib
import json
import os
import re
import shutil
import sys
import tempfile

UT = os.path.normpath(os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
SCHEMA = "asom.hyle-vendor/1"
COMMIT = "f2d9d474823500ae77378858d1786e1fa13b3df7"
FONT_DIR = "assets/fonts/hyle"
NOTE = "LICENSE-NOTE.txt"


def sha256(path):
    with open(path, "rb") as f:
        return hashlib.sha256(f.read()).hexdigest()


def norm(text):
    return " ".join(text.split())


def check(root):
    """Returns (violations, number of files hashed)."""
    bad = []
    hashed = 0
    try:
        with open(os.path.join(root, "HYLE_VENDOR.json"), encoding="utf-8") as f:
            vendor = json.load(f)
    except (OSError, ValueError) as e:
        return [f"HYLE_VENDOR.json unreadable: {e}"], 0
    if vendor.get("schema") != SCHEMA:
        bad.append(f"schema is {vendor.get('schema')!r}, expected {SCHEMA!r}")
    if vendor.get("hyleCommit") != COMMIT:
        bad.append(f"hyleCommit is {vendor.get('hyleCommit')!r}, expected {COMMIT}")
    files = vendor.get("files")
    if not isinstance(files, list) or not files:
        return bad + ["HYLE_VENDOR.json lists no files: the check would be vacuous"], 0
    listed = set()
    for e in files:
        dest = e.get("dest", "")
        listed.add(dest)
        if e.get("mode") != "verbatim":
            bad.append(f"{dest}: mode {e.get('mode')!r}, expected 'verbatim'")
        if not re.fullmatch(r"[0-9a-f]{64}", str(e.get("sha256", ""))):
            bad.append(f"{dest}: sha256 is not 64 lowercase hex digits")
        path = os.path.join(root, dest)
        if ".." in dest.split("/") or not os.path.isfile(path):
            bad.append(f"{dest}: missing")
            continue
        hashed += 1
        actual = sha256(path)
        if actual != e.get("sha256"):
            bad.append(f"{dest}: sha256 {actual} differs from the listed {e.get('sha256')} (the vendored file was edited)")
    fonts = os.path.join(root, FONT_DIR)
    ttfs = sorted(n for n in os.listdir(fonts) if n.lower().endswith(".ttf")) if os.path.isdir(fonts) else []
    if len(ttfs) < 4:
        bad.append(f"{FONT_DIR} holds {len(ttfs)} TTF files, expected 4")
    for n in ttfs:
        if f"{FONT_DIR}/{n}" not in listed:
            bad.append(f"{FONT_DIR}/{n}: a font that HYLE_VENDOR.json does not list")
    if ttfs and not os.path.isfile(os.path.join(fonts, NOTE)):
        bad.append(f"{FONT_DIR}/{NOTE} is missing: every font needs its licence note beside it")

    about_path = os.path.join(root, "qml", "AboutPage.qml")
    note_path = os.path.join(fonts, NOTE)
    if os.path.isfile(about_path) and os.path.isfile(note_path):
        about = open(about_path, encoding="utf-8").read()
        m = re.search(r"licenceNote:\s*((?:\"[^\"]*\"\s*\+?\s*)+)", about)
        shown = norm("".join(re.findall(r"\"([^\"]*)\"", m.group(1)))) if m else ""
        want = norm(open(note_path, encoding="utf-8").read())
        if shown != want:
            bad.append("AboutPage.qml licenceNote differs from LICENSE-NOTE.txt")
        if "SIL Open Font License 1.1" not in about:
            bad.append("AboutPage.qml does not name 'SIL Open Font License 1.1'")
        v = re.search(r"appVersion:\s*\"([^\"]+)\"", about)
        mf = os.path.join(root, "manifest.json.in")
        mv = re.search(r"\"version\":\s*\"([^\"]+)\"", open(mf, encoding="utf-8").read()) if os.path.isfile(mf) else None
        if not v or not mv or v.group(1) != mv.group(1):
            bad.append(f"AboutPage.qml appVersion {v.group(1) if v else None!r} differs from manifest.json.in version {mv.group(1) if mv else None!r}")
    else:
        bad.append("qml/AboutPage.qml or the licence note is missing")
    return bad, hashed


def rewrite(path, fn):
    with open(path, encoding="utf-8") as f:
        s = f.read()
    with open(path, "w", encoding="utf-8") as f:
        f.write(fn(s))


def selftest():
    failures = []
    with tempfile.TemporaryDirectory() as tmp:
        def fresh():
            d = tempfile.mkdtemp(dir=tmp)
            for rel in ("HYLE_VENDOR.json", "manifest.json.in", "qml/AboutPage.qml", "qml/tokens/HyleTokens.qml"):
                os.makedirs(os.path.dirname(os.path.join(d, rel)), exist_ok=True)
                shutil.copy(os.path.join(UT, rel), os.path.join(d, rel))
            shutil.copytree(os.path.join(UT, FONT_DIR), os.path.join(d, FONT_DIR))
            return d

        def expect(label, d, fragment):
            bad, _ = check(d)
            hit = any(fragment in b for b in bad)
            print(f"selftest: negative control '{label}': {len(bad)} violation(s) {'(detected)' if hit else '(MISSED)'}")
            if not hit:
                failures.append(f"'{label}': expected a violation containing {fragment!r}, got {bad}")

        d = fresh()
        bad, n = check(d)
        print(f"selftest: positive control (untouched copy): {len(bad)} violation(s), {n} files hashed")
        if bad or n != 6:
            failures.append(f"positive control failed: {bad} ({n} files)")

        d = fresh()
        p = os.path.join(d, FONT_DIR, "HyleGroteskClassic-Medium.ttf")
        data = bytearray(open(p, "rb").read())
        data[len(data) // 2] ^= 1
        open(p, "wb").write(bytes(data))
        expect("one-byte mutation of a font", d, "sha256")

        d = fresh()
        os.remove(os.path.join(d, FONT_DIR, NOTE))
        expect("missing LICENSE-NOTE.txt", d, "missing")

        d = fresh()
        shutil.copy(os.path.join(d, FONT_DIR, "HyleGroteskClassic-Bold.ttf"), os.path.join(d, FONT_DIR, "Extra.ttf"))
        expect("an unlisted font", d, "does not list")

        d = fresh()
        p = os.path.join(d, "qml", "AboutPage.qml")
        rewrite(p, lambda s: s.replace("not an original design", "an original design"))
        expect("licence text drifted in the About page", d, "licenceNote differs")

        d = fresh()
        p = os.path.join(d, "qml", "AboutPage.qml")
        rewrite(p, lambda s: s.replace('appVersion: "0.0.1"', 'appVersion: "9.9.9"'))
        expect("About version differs from the manifest", d, "appVersion")

        d = fresh()
        p = os.path.join(d, "HYLE_VENDOR.json")
        rewrite(p, lambda s: s.replace("f2d9d474", "f2d9d475", 1))
        expect("wrong Hyle commit", d, "hyleCommit")
    return failures


def main():
    args = sys.argv[1:]
    if args == ["--selftest"]:
        failures = selftest()
        for f in failures:
            print("VIOLATION: " + f)
        print("check_fonts selftest: " + ("FAILED" if failures else "OK (6 negative, 1 positive control)"))
        return 1 if failures else 0
    if args:
        print("usage: check_fonts.py [--selftest]", file=sys.stderr)
        return 2
    bad, hashed = check(UT)
    print(f"check_fonts: {hashed} vendored files hashed against HYLE_VENDOR.json (Hyle commit {COMMIT[:7]})")
    for b in bad:
        print("VIOLATION: " + b)
    print("check_fonts: " + ("FAILED" if bad else "OK"))
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
