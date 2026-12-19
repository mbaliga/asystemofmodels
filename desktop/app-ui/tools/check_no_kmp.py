#!/usr/bin/env python3
"""No-KMP guard (owner decision OD-1, desktop/ERRATA.md ERR-S1-DK-1). Python 3 stdlib only.

Fails on, anywhere under desktop/ (build/ and .gradle/ excluded):
  - kotlin("multiplatform"), org.jetbrains.kotlin.multiplatform, id("org.jetbrains.compose")
  - an `expect ` or `actual ` declaration in a .kt file
  - a directory named commonMain, iosMain, jsMain or wasmJsMain

  check_no_kmp.py [--root <desktop dir>]    scan (default root: the desktop/ dir above this file)
  check_no_kmp.py --selftest                negative controls: every rule must fire on a planted fixture
"""
import re
import sys
import tempfile
from pathlib import Path

BAD_DIRS = {"commonMain", "iosMain", "jsMain", "wasmJsMain"}
GRADLE_PATTERNS = [
    ("kotlin(\"multiplatform\")", re.compile(r"""kotlin\(\s*["']multiplatform["']\s*\)""")),
    ("org.jetbrains.kotlin.multiplatform", re.compile(r"org\.jetbrains\.kotlin\.multiplatform")),
    ("id(\"org.jetbrains.compose\")", re.compile(r"""id\(\s*["']org\.jetbrains\.compose["']\s*\)""")),
]
KT_PATTERN = re.compile(r"^\s*(?:(?:public|internal|private|open|abstract|sealed|data|inline|suspend|operator|override)\s+)*(expect|actual)\s+\S", re.M)
SKIP = {"build", ".gradle", ".git", "node_modules"}


def walk(root: Path):
    for p in root.rglob("*"):
        if any(part in SKIP for part in p.relative_to(root).parts):
            continue
        yield p


def scan(root: Path) -> list[str]:
    problems = []
    for p in walk(root):
        rel = p.relative_to(root).as_posix()
        if p.is_dir():
            if p.name in BAD_DIRS:
                problems.append(f"{rel}: directory named {p.name}")
            continue
        if p.suffix in (".kts", ".gradle"):
            text = p.read_text(encoding="utf-8", errors="replace")
            for name, rx in GRADLE_PATTERNS:
                if rx.search(text):
                    problems.append(f"{rel}: {name}")
        elif p.suffix == ".kt":
            text = p.read_text(encoding="utf-8", errors="replace")
            m = KT_PATTERN.search(text)
            if m:
                problems.append(f"{rel}: `{m.group(1)}` declaration")
    return problems


def selftest() -> int:
    fixtures = {
        "kotlin(multiplatform)": ("build.gradle.kts", 'plugins { kotlin("multiplatform") }\n'),
        "org.jetbrains.kotlin.multiplatform": ("m/build.gradle.kts", 'plugins { id("org.jetbrains.kotlin.multiplatform") }\n'),
        "id(org.jetbrains.compose)": ("c/build.gradle.kts", 'plugins { id("org.jetbrains.compose") version "1.8.2" }\n'),
        "expect declaration": ("e/A.kt", "package a\nexpect fun f(): Int\n"),
        "actual declaration": ("a/A.kt", "package a\nactual class C\n"),
        "commonMain dir": ("commonMain/x.txt", "x\n"),
        "iosMain dir": ("q/iosMain/x.txt", "x\n"),
        "jsMain dir": ("q/jsMain/x.txt", "x\n"),
        "wasmJsMain dir": ("q/wasmJsMain/x.txt", "x\n"),
    }
    ok = True
    for name, (rel, content) in fixtures.items():
        with tempfile.TemporaryDirectory() as d:
            f = Path(d) / rel
            f.parent.mkdir(parents=True, exist_ok=True)
            f.write_text(content, encoding="utf-8")
            found = scan(Path(d))
            print(f"selftest {name}: {'detected' if found else 'MISSED'}")
            ok &= bool(found)
    with tempfile.TemporaryDirectory() as d:  # positive control: clean tree passes
        (Path(d) / "A.kt").write_text("package a\nfun expectation() = 1\nval actualValue = 2\n", encoding="utf-8")
        (Path(d) / "build.gradle.kts").write_text('plugins { kotlin("jvm") }\n', encoding="utf-8")
        clean = scan(Path(d))
        print(f"selftest clean tree: {'passes' if not clean else 'FALSE POSITIVE ' + str(clean)}")
        ok &= not clean
    return 0 if ok else 1


def main(argv: list[str]) -> int:
    if "--selftest" in argv:
        return selftest()
    root = Path(argv[argv.index("--root") + 1]) if "--root" in argv else Path(__file__).resolve().parents[2]
    problems = scan(root)
    for p in problems:
        print(f"check_no_kmp: FAIL {p}")
    if problems:
        return 1
    print(f"check_no_kmp: OK (no multiplatform under {root})")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
