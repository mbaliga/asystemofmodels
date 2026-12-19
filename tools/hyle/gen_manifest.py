#!/usr/bin/env python3
"""Regenerate vendor/hyle/HYLE_VENDOR.json from the files currently in vendor/hyle.

Run from the repo root after a verbatim re-sync (see vendor/hyle/README.md).
Stdlib only.  Usage: python3 -I tools/hyle/gen_manifest.py [hyleCommit]
"""
import hashlib
import json
import sys

COMMIT = sys.argv[1] if len(sys.argv) > 1 else "f2d9d474823500ae77378858d1786e1fa13b3df7"
files = []


def add(dest, src):
    with open(dest, "rb") as fh:
        digest = hashlib.sha256(fh.read()).hexdigest()
    files.append({"dest": dest, "source": src, "sha256": digest, "mode": "verbatim"})


for f in ["color.json", "control.json", "dimension.json", "motion.json",
          "shadow.json", "typography.json", "MEANING.md"]:
    add("vendor/hyle/tokens/" + f, "tokens/" + f)
for w in ["Regular", "Medium", "Bold", "Light"]:
    add("vendor/hyle/fonts/HyleGroteskClassic/HyleGroteskClassic-%s.ttf" % w,
        "fonts/HyleGroteskClassic/fonts/ttf/HyleGroteskClassic-%s.ttf" % w)
add("vendor/hyle/fonts/HyleGroteskClassic/LICENSE-NOTE.txt",
    "fonts/HyleGroteskClassic/LICENSE-NOTE.txt")

with open("vendor/hyle/HYLE_VENDOR.json", "w") as out:
    json.dump({"schema": "asom.hyle-vendor/1", "hyleCommit": COMMIT, "files": files}, out, indent=2)
    out.write("\n")
print("wrote vendor/hyle/HYLE_VENDOR.json with %d files" % len(files))
