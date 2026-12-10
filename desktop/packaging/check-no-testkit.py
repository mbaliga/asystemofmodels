#!/usr/bin/env python3
"""Package check (S3 H): no test kit or FrameTap class in a package, and no classpath-extension hook in a launcher.

usage: check-no-testkit.py <dir-or-zip-or-jar>...   |   check-no-testkit.py --selftest
Scans every .jar/.zip (recursively, also inside a directory tree) for entries under xyz/mdhv/asom/desktop/testkit/ or xyz/mdhv/asom/mesh/testkit/
or any entry named *FrameTap*, and every launcher script (bin/*, *.sh, *.bat, *.cmd) for a hook that lets the environment extend the class path or
turn the test kit on (CLASSPATH=, JAVA_TOOL_OPTIONS, JDK_JAVA_OPTIONS, ASOM_TESTKIT, -Dasom.mesh.testLoopback, -Dasom.key.tier, and any expansion of
JAVA_OPTS or an <APP>_OPTS variable, in .sh and in .bat form: those reach the JVM command line, so -javaagent: or -Xbootclasspath/a: could ride in). Exit 0 only when nothing is found AND
something was scanned (an empty scan is a failure, not a pass).
"""
import io, os, re, sys, tempfile, zipfile

BAD_ENTRY = re.compile(r"(^|/)xyz/mdhv/asom/(desktop|mesh)/testkit/|FrameTap")
BAD_HOOK = re.compile(r"(?<![A-Za-z_])(CLASSPATH\s*=[^\n]*\$\{?CLASSPATH(?![^\n]*cygpath)|JAVA_TOOL_OPTIONS|JDK_JAVA_OPTIONS|ASOM_TESTKIT|asom\.mesh\.testLoopback|asom\.key\.tier)"
                      r"|[$%]\{?(?!DEFAULT_JVM_OPTS)(?:JAVA_OPTS|[A-Z][A-Z0-9]*(?:_[A-Z0-9]+)*_OPTS)\b")
LAUNCHER = re.compile(r"(\.sh|\.bat|\.cmd)$")


def scan_zip(data, label, out):
    try:
        z = zipfile.ZipFile(io.BytesIO(data))
    except zipfile.BadZipFile:
        return 0
    n = 0
    for name in z.namelist():
        n += 1
        if BAD_ENTRY.search(name):
            out.append(f"{label}: forbidden entry {name}")
        if name.endswith((".jar", ".zip")):
            n += scan_zip(z.read(name), f"{label}!{name}", out)
    return n


def scan_path(p, out):
    scanned = 0
    if os.path.isdir(p):
        for root, _, files in os.walk(p):
            for f in files:
                scanned += scan_path(os.path.join(root, f), out)
        return scanned
    base = os.path.basename(p)
    if p.endswith((".jar", ".zip")):
        with open(p, "rb") as fh:
            return max(1, scan_zip(fh.read(), p, out))
    parent = os.path.basename(os.path.dirname(p))
    if parent == "bin" or LAUNCHER.search(base):
        try:
            raw = open(p, "rb").read()
        except OSError:
            return 0
        scanned += 1
        if b"\0" in raw[:8192]:
            # a native launcher or tool (ELF, Mach-O, PE: jpackage's own launchers, the jlink runtime's java and keytool) is not a script: there is no text to expand a variable in
            return scanned
        text = raw.decode("utf-8", errors="replace")
        for i, line in enumerate(text.splitlines(), 1):
            if line.lstrip().startswith("#") or line.lstrip().lower().startswith(("rem ", "@rem")):
                continue
            if "cygpath" in line:  # the Gradle launcher's own Cygwin path conversion, not an environment hook
                continue
            if BAD_HOOK.search(line):
                out.append(f"{p}:{i}: launcher hook {line.strip()[:120]}")
    return scanned


def main(argv):
    if argv == ["--selftest"]:
        d = tempfile.mkdtemp()
        good = os.path.join(d, "good"); os.makedirs(os.path.join(good, "bin"))
        with zipfile.ZipFile(os.path.join(good, "a.jar"), "w") as z:
            z.writestr("xyz/mdhv/asom/desktop/Main.class", b"x")
        open(os.path.join(good, "bin", "asom-node"), "w").write("#!/bin/sh\nexec java -cp \"$APP/lib/*\" Main\n")
        out = []
        assert scan_path(good, out) >= 2 and not out, out
        bad = os.path.join(d, "bad"); os.makedirs(os.path.join(bad, "bin"))
        with zipfile.ZipFile(os.path.join(bad, "a.jar"), "w") as z:
            z.writestr("xyz/mdhv/asom/desktop/testkit/NodeTestLauncher.class", b"x")
            z.writestr("xyz/mdhv/asom/mesh/testkit/FrameTap.class", b"x")
        open(os.path.join(bad, "bin", "asom-node"), "w").write("#!/bin/sh\nCLASSPATH=$CLASSPATH:/x exec java Main\n")
        out = []
        scan_path(bad, out)
        assert len(out) == 3, out
        # a Gradle-style launcher that expands JAVA_OPTS and <APP>_OPTS is a hook (sh and bat), the DEFAULT_JVM_OPTS expansion alone is not
        gr = os.path.join(d, "gradle"); os.makedirs(os.path.join(gr, "bin"))
        open(os.path.join(gr, "bin", "asom-node"), "w").write('DEFAULT_JVM_OPTS=\'"-Dx=1"\'\n# JAVA_OPTS in a comment\nprintf \'%s\\n\' "$DEFAULT_JVM_OPTS $JAVA_OPTS $ASOM_NODE_OPTS" |\n')
        open(os.path.join(gr, "bin", "asom-node.bat"), "w").write('@rem JAVA_OPTS\n"%JAVA_EXE%" %DEFAULT_JVM_OPTS% %JAVA_OPTS% %ASOM_NODE_OPTS%  -classpath x\n')
        out = []
        scan_path(gr, out)
        assert len(out) == 2, out
        ok = os.path.join(d, "okl"); os.makedirs(os.path.join(ok, "bin"))
        open(os.path.join(ok, "bin", "asom"), "w").write('DEFAULT_JVM_OPTS=\'"-Dx=1"\'\nprintf \'%s\\n\' "$DEFAULT_JVM_OPTS" |\n')
        open(os.path.join(ok, "bin", "asom.bat"), "w").write('"%JAVA_EXE%" %DEFAULT_JVM_OPTS%  -classpath x\n')
        out = []
        assert scan_path(ok, out) == 2 and not out, out
        # a native binary under bin/ is counted and never read as a script (a jlink runtime has ELF files there)
        nb = os.path.join(d, "native"); os.makedirs(os.path.join(nb, "bin"))
        open(os.path.join(nb, "bin", "java"), "wb").write(b"\x7fELF\x02\x01\x01\x00" + b"\x00" * 64 + b"CLASSPATH=$CLASSPATH JAVA_TOOL_OPTIONS")
        out = []
        assert scan_path(nb, out) == 1 and not out, out
        out = []
        assert scan_path(os.path.join(d, "nothing"), out) == 0
        print("check-no-testkit selftest: OK (clean passes, 3 violations found, option-variable hooks found, empty scan is 0)")
        return 0
    if not argv:
        print(__doc__); return 2
    out, scanned = [], 0
    for p in argv:
        scanned += scan_path(p, out)
    for o in out:
        print("FAIL", o)
    if scanned == 0:
        print("FAIL nothing was scanned"); return 1
    print(f"check-no-testkit: scanned {scanned} items, {len(out)} problems")
    return 1 if out else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
