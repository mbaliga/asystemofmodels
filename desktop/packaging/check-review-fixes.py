#!/usr/bin/env python3
"""Static regression checks for the stage C review fixes that cannot run on this OS (macOS scripts) or need root (c18). Runs anywhere; standard library only.
Each check fails on the pre-fix text."""
import pathlib, re, sys
root = pathlib.Path(__file__).resolve().parents[2]
rd = lambda p: (root / p).read_text()
fails = []
def check(name, ok):
    print(("ok   " if ok else "FAIL ") + name)
    if not ok: fails.append(name)

doc = rd("desktop/docs/INSTALL.md")
deb = doc.split("## Headless Debian")[1].split("\n## ")[0]
cmds = [l for l in deb.splitlines() if re.search(r"(^|\s)asom\s+(mesh|lan|pair|doctor|--mode)", l) and not l.lstrip().startswith("#")]
check("INSTALL.md Debian: every asom verb carries --mode=system", bool(cmds) and all("--mode=system" in l for l in cmds))
check("INSTALL.md: the nft pipeline is `doctor --rule-only | sudo nft -f -`, no grep filter", "doctor --rule-only | sudo nft -f -" in doc and "grep -v '^IC-1" not in doc)

c = rd("desktop/packaging/linux/test/c18-netns.py")
check("c18: no port filter on any tcpdump", "f\"port {port}\"" not in c and "'port " not in c)
check("c18: a capture with the mesh OFF", "quiescence-mesh-off" in c)
check("c18: the rule is applied through `doctor --rule-only | nft -f -`", '"--rule-only"' in c and "rule-applied-by-pipeline" in c)

s = rd("desktop/packaging/macos/scripts/smoke-app.sh")
check("smoke-app.sh: status records ok only on exit 0", 'rec status 1 "asom status ran' not in s and re.search(r'src=\$\?', s) is not None)
p = rd("desktop/packaging/macos/scripts/build-pkg.sh")
check("build-pkg.sh: bundle is not relocatable", "--component-plist" in p and "BundleIsRelocatable false" in p)
w = rd(".github/workflows/desktop-mesh.yml")
check("workflow: asserts /Applications/asom-node.app after installer", "test -d /Applications/asom-node.app" in w)
b = rd("desktop/packaging/macos/scripts/build-app-image.sh")
check("build-app-image.sh: Set (not only Merge) for LSMinimumSystemVersion and value checks", 'Set :$k $want' in b and "LSMinimumSystemVersion CFBundleIdentifier" in b and 'got" = "$want' in b)
sys.exit(1 if fails else 0)
