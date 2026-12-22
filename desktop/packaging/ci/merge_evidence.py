#!/usr/bin/env python3
"""Merges the per-leg evidence files into one evidence.jsonl and fails the run when a step failed or an expected leg is missing (S3 stage C). Standard library only.

    merge_evidence.py <dir of downloaded evidence-* artifact folders> --out evidence.jsonl [--expect <artifact folder name> ...]

A leg is the folder an `evidence-*` artifact was downloaded into. A folder that holds no JSON line is a MISSING leg (a runner that never ran, or a capacity cancel: that is
BLOCKED(runner capacity), never a pass). Every line is labelled VIRTUALIZED - NOT DEVICE EVIDENCE by its producer; this script adds the leg name.
"""
import argparse, glob, json, os, sys

ap = argparse.ArgumentParser()
ap.add_argument("dir")
ap.add_argument("--out", required=True)
ap.add_argument("--expect", nargs="*", default=[])
a = ap.parse_args()
rows, failed, legs = [], [], {}
for leg in sorted(os.listdir(a.dir)) if os.path.isdir(a.dir) else []:
    n = 0
    for f in sorted(glob.glob(os.path.join(a.dir, leg, "**", "*.jsonl"), recursive=True)):
        for line in open(f, encoding="utf-8"):
            line = line.strip()
            if not line:
                continue
            try:
                o = json.loads(line)
            except ValueError:
                failed.append(f"{leg}: unreadable evidence line in {os.path.basename(f)}")
                continue
            o["leg"] = leg
            rows.append(o)
            n += 1
            if o.get("ok") is False:
                failed.append(f"{leg}: step {o.get('step')} FAILED: {str(o.get('detail'))[:160]}")
    legs[leg] = n
missing = [e for e in a.expect if legs.get(e, 0) == 0]
with open(a.out, "w", encoding="utf-8") as f:
    for r in rows:
        f.write(json.dumps(r) + "\n")
for leg, n in legs.items():
    print(f"leg {leg}: {n} evidence lines")
for m in missing:
    print(f"MISSING leg {m}: no evidence (BLOCKED(runner capacity) if the runner never started; otherwise a failed job)")
for x in failed:
    print("FAILED", x)
print(f"evidence.jsonl: {len(rows)} lines, {len(failed)} failed steps, {len(missing)} missing legs")
sys.exit(1 if failed or missing or not rows else 0)
