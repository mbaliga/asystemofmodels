#!/usr/bin/env python3
"""Colour-vision-deficiency arithmetic check for the asom semantic pair (stdlib only).

NOTE: this is an E0 ARITHMETIC check, not a usability study. It simulates three
dichromacies with a published linear model and measures colour difference and
contrast. It proves nothing about real users. Shape + label redundancy
(CLAUDE.md invariant 6) is STILL MANDATORY regardless of this result.

Reads vendor/hyle/tokens/color.json (DTCG). Required values (fails if absent or different):
  color.palette.accent.violet     #8E7BFF
  color.palette.provenance.cloud  #35E0FF
  color.palette.field.void / .near (read; used as backgrounds)
Asserts, and never lowers a threshold silently:
  DeltaE00(violet, cyan) >= 20 under normal, protan, deutan and tritan vision
  WCAG contrast of violet and of cyan against field.void >= 4.5:1
Prints the measured table either way; exits nonzero listing the numbers on failure.

References:
  * Machado, Oliveira, Fernandes (2009), "A Physiologically-based Model for Simulation of
    Color Vision Deficiency", IEEE TVCG 15(6), 1291-1298. Matrices below are the published
    severity-1.0 values, applied to LINEAR sRGB.
  * CIEDE2000: Sharma, Wu, Dalal (2005), "The CIEDE2000 Color-Difference Formula:
    Implementation Notes, Supplementary Test Data, and Mathematical Observations".
  * WCAG 2.x relative luminance / contrast ratio (W3C).
"""
import json
import math
import os
import sys

# Machado et al. 2009, severity 1.0 (rows act on linear [R, G, B]).
MACHADO = {
    "protan": [[0.152286, 1.052583, -0.204868],
               [0.114503, 0.786281, 0.099216],
               [-0.003882, -0.048116, 1.051998]],
    "deutan": [[0.367322, 0.860646, -0.227968],
               [0.280085, 0.672501, 0.047413],
               [-0.011820, 0.042940, 0.968881]],
    "tritan": [[1.255528, -0.076749, -0.178779],
               [-0.078411, 0.930809, 0.147602],
               [0.004733, 0.691367, 0.303900]],
}
D65 = (0.95047, 1.0, 1.08883)
MIN_DE = 20.0
MIN_CONTRAST = 4.5
EXPECT = {
    ("color", "palette", "accent", "violet"): "#8e7bff",
    ("color", "palette", "provenance", "cloud"): "#35e0ff",
}
FIELD = {"void": ("color", "palette", "field", "void"), "near": ("color", "palette", "field", "near")}


def hex_to_rgb(h):
    h = h.strip().lstrip("#")
    if len(h) != 6:
        raise ValueError("not a 6-digit opaque hex colour: %r" % h)
    return tuple(int(h[i:i + 2], 16) / 255.0 for i in (0, 2, 4))


def lin(c):
    return c / 12.92 if c <= 0.04045 else ((c + 0.055) / 1.055) ** 2.4


def delin(c):
    c = min(1.0, max(0.0, c))
    return 12.92 * c if c <= 0.0031308 else 1.055 * c ** (1 / 2.4) - 0.055


def simulate(rgb, kind):
    """rgb in 0..1 sRGB -> simulated sRGB (clipped)."""
    if kind == "normal":
        return rgb
    m = MACHADO[kind]
    l = [lin(c) for c in rgb]
    out = [sum(m[r][k] * l[k] for k in range(3)) for r in range(3)]
    return tuple(delin(c) for c in out)


def rel_luminance(rgb):
    r, g, b = (lin(c) for c in rgb)
    return 0.2126 * r + 0.7152 * g + 0.0722 * b


def contrast(a, b):
    la, lb = rel_luminance(a), rel_luminance(b)
    hi, lo = max(la, lb), min(la, lb)
    return (hi + 0.05) / (lo + 0.05)


def to_lab(rgb):
    r, g, b = (lin(c) for c in rgb)
    x = 0.4124564 * r + 0.3575761 * g + 0.1804375 * b
    y = 0.2126729 * r + 0.7151522 * g + 0.0721750 * b
    z = 0.0193339 * r + 0.1191920 * g + 0.9503041 * b

    def f(t):
        return t ** (1 / 3) if t > 216 / 24389 else (24389 / 27 * t + 16) / 116
    fx, fy, fz = f(x / D65[0]), f(y / D65[1]), f(z / D65[2])
    return (116 * fy - 16, 500 * (fx - fy), 200 * (fy - fz))


def ciede2000(l1, l2):
    L1, a1, b1 = l1
    L2, a2, b2 = l2
    C1, C2 = math.hypot(a1, b1), math.hypot(a2, b2)
    Cb = (C1 + C2) / 2
    G = 0.5 * (1 - math.sqrt(Cb ** 7 / (Cb ** 7 + 25 ** 7)))
    a1p, a2p = (1 + G) * a1, (1 + G) * a2
    C1p, C2p = math.hypot(a1p, b1), math.hypot(a2p, b2)
    h1p = math.degrees(math.atan2(b1, a1p)) % 360 if C1p else 0.0
    h2p = math.degrees(math.atan2(b2, a2p)) % 360 if C2p else 0.0
    dLp, dCp = L2 - L1, C2p - C1p
    if C1p * C2p == 0:
        dhp = 0.0
    else:
        dhp = h2p - h1p
        if dhp > 180:
            dhp -= 360
        elif dhp < -180:
            dhp += 360
    dHp = 2 * math.sqrt(C1p * C2p) * math.sin(math.radians(dhp / 2))
    Lbp, Cbp = (L1 + L2) / 2, (C1p + C2p) / 2
    if C1p * C2p == 0:
        hbp = h1p + h2p
    elif abs(h1p - h2p) <= 180:
        hbp = (h1p + h2p) / 2
    elif h1p + h2p < 360:
        hbp = (h1p + h2p + 360) / 2
    else:
        hbp = (h1p + h2p - 360) / 2
    T = (1 - 0.17 * math.cos(math.radians(hbp - 30)) + 0.24 * math.cos(math.radians(2 * hbp))
         + 0.32 * math.cos(math.radians(3 * hbp + 6)) - 0.20 * math.cos(math.radians(4 * hbp - 63)))
    dth = 30 * math.exp(-(((hbp - 275) / 25) ** 2))
    Rc = 2 * math.sqrt(Cbp ** 7 / (Cbp ** 7 + 25 ** 7))
    Sl = 1 + 0.015 * (Lbp - 50) ** 2 / math.sqrt(20 + (Lbp - 50) ** 2)
    Sc = 1 + 0.045 * Cbp
    Sh = 1 + 0.015 * Cbp * T
    Rt = -math.sin(math.radians(2 * dth)) * Rc
    return math.sqrt((dLp / Sl) ** 2 + (dCp / Sc) ** 2 + (dHp / Sh) ** 2
                     + Rt * (dCp / Sc) * (dHp / Sh))


def pair_table(a_hex, b_hex):
    a, b = hex_to_rgb(a_hex), hex_to_rgb(b_hex)
    return {k: ciede2000(to_lab(simulate(a, k)), to_lab(simulate(b, k)))
            for k in ("normal", "protan", "deutan", "tritan")}


def dig(doc, path):
    cur = doc
    for p in path:
        if not isinstance(cur, dict) or p not in cur:
            return None
        cur = cur[p]
    return cur.get("$value") if isinstance(cur, dict) else None


def run(color_json):
    with open(color_json, encoding="utf-8") as fh:
        doc = json.load(fh)
    fails = []
    vals = {}
    for path, want in EXPECT.items():
        v = dig(doc, path)
        name = ".".join(path)
        if v is None:
            fails.append("token not found: %s" % name)
        elif v.lower() != want:
            fails.append("token %s is %s, expected %s" % (name, v, want))
        vals[path] = v
    fields = {}
    for k, path in FIELD.items():
        v = dig(doc, path)
        if v is None:
            fails.append("token not found: %s" % ".".join(path))
        fields[k] = v
    if fails:
        return fails
    violet = vals[("color", "palette", "accent", "violet")]
    cyan = vals[("color", "palette", "provenance", "cloud")]
    try:
        tbl = pair_table(violet, cyan)
        rows = []
        for name, hx in (("accent.violet", violet), ("provenance.cloud", cyan)):
            rows.append((name, hx, contrast(hex_to_rgb(hx), hex_to_rgb(fields["void"])),
                         contrast(hex_to_rgb(hx), hex_to_rgb(fields["near"]))))
    except ValueError as exc:
        return ["cannot parse colour: %s" % exc]
    print("Pair violet %s vs cloud %s  (CIEDE2000, Machado 2009 severity 1.0)" % (violet, cyan))
    print("  vision    DeltaE00   threshold")
    for k, v in tbl.items():
        print("  %-8s  %8.2f   >= %.0f  %s" % (k, v, MIN_DE, "ok" if v >= MIN_DE else "BELOW"))
        if v < MIN_DE:
            fails.append("DeltaE00 under %s is %.2f (< %.0f)" % (k, v, MIN_DE))
    print("Contrast (WCAG 2.x)")
    print("  colour             hex        vs field.void(%s)  vs field.near(%s)" % (fields["void"], fields["near"]))
    for name, hx, cv, cn in rows:
        print("  %-17s  %s   %8.2f:1          %8.2f:1" % (name, hx, cv, cn))
        if cv < MIN_CONTRAST:
            fails.append("%s contrast vs field.void is %.2f:1 (< %.1f:1)" % (name, cv, MIN_CONTRAST))
    return fails


def selftest():
    bad = 0

    def report(name, ok, detail=""):
        nonlocal bad
        print("%s  %s %s" % ("PASS" if ok else "FAIL", name, detail))
        if not ok:
            bad += 1

    # CIEDE2000 against Sharma et al. 2005 supplementary data (pairs 1, 2, 3).
    ref = [((50.0, 2.6772, -79.7751), (50.0, 0.0, -82.7485), 2.0425),
           ((50.0, 3.1571, -77.2803), (50.0, 0.0, -82.7485), 2.8615),
           ((50.0, 2.8361, -74.0200), (50.0, 0.0, -82.7485), 3.4412)]
    ok = all(abs(ciede2000(a, b) - e) < 1e-3 for a, b, e in ref)
    report("CIEDE2000 matches Sharma 2005 reference pairs", ok)
    # sanity: black/white contrast is 21:1
    report("WCAG contrast black/white = 21", abs(contrast((0, 0, 0), (1, 1, 1)) - 21.0) < 1e-9)
    # a red/green pair that is near-identical under deutan simulation must FAIL the threshold
    red_green = ("#b5651d", "#7a8b1d")  # chosen to collapse under deutan; value asserted below
    t = pair_table(*red_green)
    report("red/green pair collapses under deutan (DeltaE00 < 20)", t["deutan"] < MIN_DE,
           "(deutan %.2f)" % t["deutan"])
    # a pair that is identical outright must give 0 and so fail
    t2 = pair_table("#336699", "#336699")
    report("identical pair gives DeltaE00 = 0", t2["deutan"] == 0.0)
    # and run() on a tree with a swapped red/green pair must report a failure
    import tempfile
    d = tempfile.mkdtemp(prefix="cvd-selftest-")
    try:
        p = os.path.join(d, "color.json")
        with open(p, "w") as fh:
            json.dump({"color": {"palette": {
                "accent": {"violet": {"$value": "#8e7bff"}},
                "provenance": {"cloud": {"$value": "#35e0ff"}},
                "field": {"void": {"$value": "#000000"}, "near": {"$value": "#0a0809"}}}}}, fh)
        # redirect output while running a mutated copy
        doc = json.load(open(p))
        doc["color"]["palette"]["provenance"]["cloud"]["$value"] = "#35e0fe"
        json.dump(doc, open(p, "w"))
        so, sys.stdout = sys.stdout, open(os.devnull, "w")
        try:
            f = run(p)
        finally:
            sys.stdout.close()
            sys.stdout = so
        report("changed token value is refused", any("expected" in x for x in f))
        doc = {"color": {"palette": {}}}
        json.dump(doc, open(p, "w"))
        f = run(p)
        report("missing token is refused", any("not found" in x for x in f))
    finally:
        import shutil
        shutil.rmtree(d, ignore_errors=True)
    print("selftest: %s" % ("ok" if bad == 0 else "%d failure(s)" % bad))
    return 0 if bad == 0 else 1


def main(argv):
    if "--selftest" in argv:
        return selftest()
    root = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", ".."))
    path = os.path.join(root, "vendor/hyle/tokens/color.json")
    fails = run(path)
    for f in fails:
        print("FAIL: " + f)
    if not fails:
        print("cvd_check: OK (E0 arithmetic check only; shape+label redundancy still mandatory)")
    return 1 if fails else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
