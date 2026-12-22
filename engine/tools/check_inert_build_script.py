#!/usr/bin/env python3
"""Fails if engine/build.gradle.kts contains anything but comments and blank lines. Python 3 standard library only.

  python3 -I engine/tools/check_inert_build_script.py [path]        (default: engine/build.gradle.kts next to this tool)
  python3 -I engine/tools/check_inert_build_script.py --selftest

Why: the desktop and ubuntu-touch builds map ':engine' -> engine/ as a PARENT project, so Gradle evaluates
engine/build.gradle.kts in those builds too. A plugin, repository or task there would silently change them.
Only `//` line comments, `/* ... */` block comments and blank lines are allowed. A comment marker inside a string cannot
hide code, because there are no strings: any other character outside a comment is a failure.
"""
import os
import sys


def violations(text):
    """Returns [(line, text)] for every non-comment, non-blank content."""
    out, in_block = [], False
    for n, raw in enumerate(text.splitlines(), 1):
        line, i, code = raw, 0, False
        while i < len(line):
            if in_block:
                j = line.find("*/", i)
                if j < 0:
                    i = len(line)
                else:
                    in_block = False
                    i = j + 2
                continue
            if line.startswith("//", i):
                break
            if line.startswith("/*", i):
                in_block = True
                i += 2
                continue
            if not line[i].isspace():
                code = True
                break
            i += 1
        if code:
            out.append((n, raw.strip()))
    if in_block:
        out.append((len(text.splitlines()), "unterminated /* comment"))
    return out


def selftest():
    assert violations("") == []
    assert violations("// a\n\n   // b\n/* c */\n/*\n multi\n*/\n") == []
    for bad in ("plugins { }", "// c\nval x = 1", "/* c */ val x = 1", "tasks.register(\"x\")", "/* open\n code? */ x", "/* never closed"):
        assert violations(bad), bad
    with open(default_path()) as f:
        assert violations(f.read()) == [], "the committed engine/build.gradle.kts must be inert"
    print("check_inert_build_script selftest OK (2 clean controls, 6 violation controls, committed file inert)")


def default_path():
    return os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "build.gradle.kts")


def main(argv):
    if argv[:1] == ["--selftest"]:
        selftest()
        return 0
    path = argv[0] if argv else default_path()
    try:
        with open(path) as f:
            text = f.read()
    except OSError as e:
        print("FAIL cannot read %s: %s" % (path, e))
        return 1
    v = violations(text)
    if v:
        for n, t in v:
            print("FAIL %s:%d is not a comment: %s" % (path, n, t))
        return 1
    print("OK   %s is inert (comments and blank lines only)" % path)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
