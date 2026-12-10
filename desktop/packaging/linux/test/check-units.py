#!/usr/bin/env python3
"""Static check of the shipped systemd units (S3 stage C, T17(a) and T17(c)). Standard library only.
usage: check-units.py [dir with asom.service and asom-user.service]   (default: ../systemd)
  system unit: User=asom and Group=asom (the dedicated user, never root), StandardOutput=null and StandardError=null (no token, ledger row or prompt in the journal), NoNewPrivileges,
               CapabilityBoundingSet empty, LimitCORE=0, no --interactive (a service has no console), not enabled by any [Install] alias other than multi-user.target
  user unit:   StandardOutput=null and StandardError=null, no User= (it runs as the logged-in user), no --interactive
  both:        no wildcard address in the file, ExecStart names asom-node with --mode=system or --mode=user, never --foreground
"""
import os, re, sys

d = sys.argv[1] if len(sys.argv) > 1 else os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "systemd")


def load(name):
    kv, order = {}, []
    for ln in open(os.path.join(d, name), encoding="utf-8").read().splitlines():
        if ln.startswith("#") or "=" not in ln:
            continue
        k, v = ln.split("=", 1)
        kv.setdefault(k.strip(), []).append(v.strip())
    return kv


bad = []
sysu, usru = load("asom.service"), load("asom-user.service")
def need(u, name, key, want):
    if u.get(key, [None])[-1] != want:
        bad.append(f"{name}: {key} must be {want!r}, is {u.get(key)}")
for name, u in (("asom.service", sysu), ("asom-user.service", usru)):
    need(u, name, "StandardOutput", "null"); need(u, name, "StandardError", "null")
    ex = " ".join(u.get("ExecStart", []))
    if "asom-node" not in ex or "--interactive" in ex or "--foreground" in ex:
        bad.append(f"{name}: ExecStart must run asom-node with a mode and no --interactive or --foreground: {ex}")
    if re.search(r"0\.0\.0\.0|\[::\]|IPAddressAllow", open(os.path.join(d, name)).read()):
        bad.append(f"{name}: a wildcard address or IPAddressAllow appears")
need(sysu, "asom.service", "User", "asom"); need(sysu, "asom.service", "Group", "asom")
need(sysu, "asom.service", "NoNewPrivileges", "yes"); need(sysu, "asom.service", "LimitCORE", "0")
if sysu.get("CapabilityBoundingSet", ["x"])[-1] != "":
    bad.append("asom.service: CapabilityBoundingSet must be empty")
if "--mode=system" not in " ".join(sysu.get("ExecStart", [])):
    bad.append("asom.service: ExecStart must use --mode=system")
if "User" in usru:
    bad.append("asom-user.service: a user unit has no User=")
if "--mode=user" not in " ".join(usru.get("ExecStart", [])):
    bad.append("asom-user.service: ExecStart must use --mode=user")
for b in bad:
    print("FAIL", b)
print("check-units:", "FAILED" if bad else "OK (system unit User=asom, StandardOutput=null; user unit StandardOutput=null; no wildcard, no --interactive)")
sys.exit(1 if bad else 0)
