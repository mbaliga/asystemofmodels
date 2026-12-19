#!/usr/bin/env python3
"""Generate fixtures/s2/fit_vectors.json with an INDEPENDENT Python reference implementation of the
S2 RamRule / device-fit / starter-selection rules. The JVM test (core/catalogue FitVectorsTest) and the
Swift lane both run the same file, so a bug in either implementation shows up as a disagreement with this one.

Run:  python3 -I tools/catalogue/gen_fit_vectors.py [--check]
  --check  exits non-zero if the committed file differs from what this script generates.
"""
import json
import os
import sys

MiB = 1 << 20
HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.normpath(os.path.join(HERE, "..", ".."))
STARTER = os.path.join(ROOT, "fixtures", "catalogue.starter.v1.json")
OUT = os.path.join(ROOT, "fixtures", "s2", "fit_vectors.json")
PERMILLE = {"watch": 600, "phone": 700, "tablet": 700}
ALLOWED = {"Apache-2.0", "MIT"}


def nctx(cls):
    return 1024 if cls == "watch" else 2048


def need(b, kv, n):
    return b + n * kv + 300 * MiB


def ref_fit(model, p):
    f = model["files"][0]
    kv = f.get("kvBytesPerToken")
    if kv is None or p["deviceClass"] not in model["deviceClasses"]:
        n = None if kv is None else need(f["bytes"], kv, nctx(p["deviceClass"]))
        return False, n
    n = need(f["bytes"], kv, nctx(p["deviceClass"]))
    ok = n <= p["totalRamBytes"] * PERMILLE.get(p["deviceClass"], 750) // 1000
    if p.get("availableAppBytes") is not None and n > p["availableAppBytes"]:
        ok = False
    if p["freeStorageBytes"] < f["bytes"] + 64 * MiB:
        ok = False
    return ok, n


KNOWN_OS = {"android", "wearos", "ios", "ipados", "watchos", "macos", "windows", "linux", "ubuntu-touch"}


def spec(rule, p):
    cls, sep, rest = rule.partition(":")
    if cls != p["deviceClass"]:
        return 0
    if not sep:
        return 1
    if rest in KNOWN_OS:
        return 2 if rest == p["os"] else 0
    for arch in ("x86_64", "aarch64"):
        if rest.endswith("-" + arch):
            return 3 if (rest[: -len(arch) - 1] == p["os"] and arch == p["arch"]) else 0
    return 0


def valid(m, include_ci_licence=False):
    f = m["files"][0]
    if not m.get("ciOnly") and m.get("licence") not in ALLOWED:
        return False
    if f.get("kvBytesPerToken") is None:
        return False
    exp = -(-need(f["bytes"], f["kvBytesPerToken"], 2048) // MiB) * MiB
    return m.get("minRamBytes") == exp


def ref_list(models, p, include_ci):
    ents = [m for m in models if valid(m) and m.get("oneClick") and (include_ci or not m.get("ciOnly"))]
    ents.sort(key=lambda m: (m["oneClick"]["order"], m["id"]))
    fitting = [m for m in ents if ref_fit(m, p)[0] and not m.get("ciOnly")]
    best, bs = None, 0
    for m in fitting:
        s = max([spec(r, p) for r in m["oneClick"]["starterFor"]] or [0])
        if s > bs:
            best, bs = m, s
    if best is None and fitting:
        best = fitting[0]
    return [m["id"] for m in ents], (best["id"] if best else None)


def prof(cls, os_, arch, ram_gib=None, ram=None, free_gib=500, app=None):
    return {"deviceClass": cls, "os": os_, "arch": arch,
            "totalRamBytes": ram if ram is not None else int(ram_gib * (1 << 30)),
            "freeStorageBytes": int(free_gib * (1 << 30)), "availableAppBytes": app}


def inline(mid, bytes_, kv, classes, licence="Apache-2.0", order=1, starter=(), ci=False, with_kv=True, minram=None):
    f = {"url": "https://huggingface.co/x/y/resolve/" + "a" * 40 + "/m.gguf", "sha256": "b" * 64, "bytes": bytes_,
         "revision": "a" * 40, "format": "gguf", "hosts": ["huggingface.co", "*.hf.co"], "shaSource": "hashed"}
    if with_kv:
        f["kvBytesPerToken"] = kv
    m = {"id": mid, "family": "t", "kind": "chat", "files": [f], "licence": licence, "deviceClasses": classes,
         "oneClick": {"starterFor": list(starter), "order": order}, "minRamBytes": minram, "ciOnly": ci}
    if with_kv and minram is None:
        m["minRamBytes"] = -(-need(bytes_, kv, 2048) // MiB) * MiB
    return m


def main():
    starter = json.load(open(STARTER))
    sm = {m["id"]: m for m in starter["models"]}
    cases = []

    def fit_case(name, model, p, ref=None):
        ok, n = ref_fit(model, p)
        c = {"name": name, "type": "fit", "profile": p, "expect": {"ok": ok, "needBytes": n}}
        if ref:
            c["starterId"] = ref
        else:
            c["model"] = model
        cases.append(c)

    def list_case(name, p, models=None, include_ci=False):
        ms = starter["models"] if models is None else models
        ids, st = ref_list(ms, p, include_ci)
        c = {"name": name, "type": "list", "profile": p, "includeCiOnly": include_ci,
             "expect": {"ids": ids, "starter": st}}
        if models is None:
            c["useStarter"] = True
        else:
            c["models"] = models
        cases.append(c)

    # --- starter selection per class / os / arch (starter catalogue)
    list_case("watch watchos 1GiB", prof("watch", "watchos", "arm64_32", 1))
    list_case("watch wearos 2GiB", prof("watch", "wearos", "aarch64", 2))
    list_case("phone android 8GiB", prof("phone", "android", "aarch64", 8))
    list_case("phone ubuntu-touch 3GiB (os tie-break over class-only)", prof("phone", "ubuntu-touch", "aarch64", 3))
    list_case("phone ubuntu-touch 8GiB (class:os beats class)", prof("phone", "ubuntu-touch", "aarch64", 8))
    ut_arch = inline("ut-arch", 100 * MiB, 1000, ["phone"], order=1, starter=["phone:ubuntu-touch-aarch64"])
    ut_plain = inline("ut-plain", 100 * MiB, 1000, ["phone"], order=2, starter=["phone"])
    list_case("phone ubuntu-touch aarch64 (class:os-arch rule with dashed os)", prof("phone", "ubuntu-touch", "aarch64", 8), [ut_plain, ut_arch])
    list_case("phone ubuntu-touch x86_64 (arch suffix mismatch falls to class)", prof("phone", "ubuntu-touch", "x86_64", 8), [ut_arch, ut_plain])
    list_case("phone ios 6GiB", prof("phone", "ios", "aarch64", 6))
    list_case("phone android 1GiB (falls to first fitting)", prof("phone", "android", "aarch64", 1))
    list_case("phone android 256MiB (nothing fits)", prof("phone", "android", "aarch64", ram=256 * MiB))
    list_case("tablet android 8GiB", prof("tablet", "android", "aarch64", 8))
    list_case("tablet ipados 12GiB", prof("tablet", "ipados", "aarch64", 12))
    list_case("handheld linux x86_64 16GiB (Steam Deck)", prof("handheld", "linux", "x86_64", 16))
    list_case("laptop macos x86_64 16GiB (os-arch beats class)", prof("laptop", "macos", "x86_64", 16))
    list_case("laptop macos aarch64 16GiB", prof("laptop", "macos", "aarch64", 16))
    list_case("laptop macos aarch64 4GiB (8B does not fit)", prof("laptop", "macos", "aarch64", 4))
    list_case("laptop windows x86_64 16GiB", prof("laptop", "windows", "x86_64", 16))
    list_case("laptop windows aarch64 16GiB", prof("laptop", "windows", "aarch64", 16))
    list_case("laptop linux aarch64 8GiB", prof("laptop", "linux", "aarch64", 8))
    list_case("desktop linux x86_64 32GiB", prof("desktop", "linux", "x86_64", 32))
    list_case("desktop macos aarch64 64GiB", prof("desktop", "macos", "aarch64", 64))
    list_case("desktop windows x86_64 6GiB (falls to first fitting)", prof("desktop", "windows", "x86_64", 6))
    list_case("desktop linux aarch64 32GiB", prof("desktop", "linux", "aarch64", 32))
    list_case("desktop low storage", prof("desktop", "linux", "x86_64", 32, free_gib=0.2))
    list_case("phone ciOnly hidden", prof("phone", "android", "aarch64", 8))
    list_case("phone ciOnly shown", prof("phone", "android", "aarch64", 8), include_ci=True)

    # --- fit on starter rows
    fit_case("qwen3-8b on desktop 32GiB", sm["qwen3-8b"], prof("desktop", "linux", "x86_64", 32), "qwen3-8b")
    fit_case("qwen3-14b on 8GiB desktop (does not fit)", sm["qwen3-14b"], prof("desktop", "linux", "x86_64", 8), "qwen3-14b")
    fit_case("qwen3-14b on 16GiB desktop", sm["qwen3-14b"], prof("desktop", "linux", "x86_64", 16), "qwen3-14b")
    fit_case("smollm2-135m on watch 1GiB nCtx 1024", sm["smollm2-135m-instruct-q4km"], prof("watch", "watchos", "arm64_32", 1),
             "smollm2-135m-instruct-q4km")
    fit_case("qwen3-embedding on phone 8GiB", sm["qwen3-embedding-0.6b"], prof("phone", "android", "aarch64", 8), "qwen3-embedding-0.6b")
    fit_case("class not supported (14B on phone)", sm["qwen3-14b"], prof("phone", "android", "aarch64", 64), "qwen3-14b")

    # --- thresholds on inline models
    K = 1000
    ram = 10_000_000_000
    limit = ram * 700 // 1000
    b_exact = limit - 300 * MiB - 2048 * K
    fit_case("phone RAM need exactly at the 700 permille threshold", inline("t", b_exact, K, ["phone"]), prof("phone", "android", "aarch64", ram=ram))
    fit_case("phone RAM need one byte over the threshold", inline("t", b_exact + 1, K, ["phone"]), prof("phone", "android", "aarch64", ram=ram))
    wram = 1_000_000_000
    wlimit = wram * 600 // 1000
    b_w = wlimit - 300 * MiB - 1024 * K
    fit_case("watch need at nCtx 1024 exactly at 600 permille", inline("t", b_w, K, ["watch"]), prof("watch", "wearos", "aarch64", ram=wram))
    m_w = inline("t", b_w - 1, K, ["watch", "phone"])
    fit_case("watch nCtx 1024: fits (need = limit - 1)", m_w, prof("watch", "wearos", "aarch64", ram=wram))
    fit_case("same model on a phone, nCtx 2048 and a ~600M limit: does not fit", m_w, prof("phone", "android", "aarch64", ram=857_142_857))
    fit_case("tablet 700 permille threshold", inline("t", b_exact, K, ["tablet"]), prof("tablet", "android", "aarch64", ram=ram))
    dram = 8_000_000_000
    dlimit = dram * 750 // 1000
    b_d = dlimit - 300 * MiB - 2048 * K
    fit_case("desktop 750 permille exactly", inline("t", b_d, K, ["desktop"]), prof("desktop", "linux", "x86_64", ram=dram))
    fit_case("desktop 750 permille plus one", inline("t", b_d + 1, K, ["desktop"]), prof("desktop", "linux", "x86_64", ram=dram))
    m_app = inline("t", 100 * MiB, K, ["phone"])
    n_app = need(100 * MiB, K, 2048)
    fit_case("availableAppBytes binds (need - 1)", m_app, prof("phone", "android", "aarch64", 64, app=n_app - 1))
    fit_case("availableAppBytes equal to need fits", m_app, prof("phone", "android", "aarch64", 64, app=n_app))
    fit_case("availableAppBytes null does not bind", m_app, prof("phone", "android", "aarch64", 64))
    p_st = prof("phone", "android", "aarch64", 64)
    p_st["freeStorageBytes"] = 100 * MiB + 64 * MiB - 1
    fit_case("free storage one byte short of bytes + 64MiB", m_app, p_st)
    p_st2 = dict(p_st)
    p_st2["freeStorageBytes"] = 100 * MiB + 64 * MiB
    fit_case("free storage exactly bytes + 64MiB", m_app, p_st2)
    fit_case("missing kvBytesPerToken is not fit", inline("t", 100 * MiB, K, ["phone"], with_kv=False), prof("phone", "android", "aarch64", 64))

    # --- list-level validation on inline models
    good = inline("good", 100 * MiB, K, ["phone"], order=1, starter=["phone"])
    gpl = inline("gpl", 100 * MiB, K, ["phone"], licence="GPL-3.0-only", order=2)
    nokv = inline("nokv", 100 * MiB, K, ["phone"], order=3, with_kv=False)
    ci_nolic = inline("ci", 100 * MiB, K, ["phone"], licence=None, order=4, ci=True)
    badram = inline("badram", 100 * MiB, K, ["phone"], order=5, minram=1)
    p = prof("phone", "android", "aarch64", 8)
    list_case("rejected licence, missing kv and bad minRamBytes are never listed", p, [good, gpl, nokv, badram])
    list_case("ciOnly with null licence is hidden by default", p, [good, ci_nolic])
    list_case("ciOnly with null licence is listed when included but never the starter", p, [good, ci_nolic], include_ci=True)

    doc = {"schema": "asom.fit-vectors/1", "note": "generated by tools/catalogue/gen_fit_vectors.py; run by the JVM and Swift lanes",
           "cases": cases}
    text = json.dumps(doc, indent=1) + "\n"
    if "--check" in sys.argv:
        cur = open(OUT).read() if os.path.exists(OUT) else ""
        if cur != text:
            print("fit_vectors.json is stale; regenerate with tools/catalogue/gen_fit_vectors.py", file=sys.stderr)
            return 1
        print("fit_vectors.json up to date (%d cases)" % len(cases))
        return 0
    os.makedirs(os.path.dirname(OUT), exist_ok=True)
    open(OUT, "w").write(text)
    print("wrote %s (%d cases)" % (OUT, len(cases)))
    return 0


if __name__ == "__main__":
    sys.exit(main())
