#!/usr/bin/env python3
"""Invariants 6 and 7 at the token seam (static), plus the Hyle Design System rule. Standard library only.

  * qml/tokens/HyleTokens.qml is the vendored Hyle file: its sha256 equals the recorded one (HyleTokens.qml.sha256). It may CONTAIN
    red and green values; Tokens.qml may not BIND them (denylist: Danger, Success, ProvenanceNative, MaterialSmog, Warning, Signal*);
  * qml/tokens/Tokens.qml binds every colour and size by reference to HyleTokens (no colour or number literal in it, except the
    declared desktop-window multipliers of spacing.16 in SEAM_MULTIPLIERS: Hyle has no window-size token);
  * the semantic pair resolves exactly to violet #8E7BFF and cyan #35E0FF;
  * every BOUND colour token resolves to the pair or a low-saturation neutral: none has a red or green hue at saturation > 0.25;
  * no colour literal (#rgb, #rrggbb, #aarrggbb, Qt.rgba, Qt.hsla, a CSS colour name) appears in any other QML or JS file, so a
    page can only name a token;
  * no page assigns (as a QML binding or a JS assignment) a numeric literal to a geometry, font, border, radius or duration property, uses units.gu or Tokens.gu, or names a
    font family / weight / spacing literal: sizes come from Tokens (which come from Hyle);
  * the shape tokens are pairwise different (colour is never the only signal).
Prints one line per check; exits non-zero on a violation."""
import colorsys
import hashlib
import os
import re
import sys

ROOT = os.path.normpath(os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
QML = os.path.join(ROOT, "qml")
TOKENS = os.path.join(QML, "tokens", "Tokens.qml")
HYLE = os.path.join(QML, "tokens", "HyleTokens.qml")
HYLE_SHA = os.path.join(QML, "tokens", "HyleTokens.qml.sha256")
HYLE_COMMIT = "f2d9d474823500ae77378858d1786e1fa13b3df7"
# Hyle tokens that are red or green (or the signal family); they may exist in the vendored file but Tokens.qml may not bind them
FORBIDDEN_BINDINGS = re.compile(r"(Danger|Success|Warning|ProvenanceNative|MaterialSmog|MaterialLight|PaletteSignal|FeedbackDanger|FeedbackSuccess|FeedbackWarning)")
# property names a page may not assign a numeric literal to (0 is allowed; 1 only for opacity)
GEOMETRY = re.compile(r"(?<![\w.])((?:anchors\.|font\.|border\.)?(?:margins|topMargin|bottomMargin|leftMargin|rightMargin|"
                      r"horizontalCenterOffset|verticalCenterOffset|spacing|padding|topPadding|bottomPadding|leftPadding|rightPadding|"
                      r"width|height|implicitWidth|implicitHeight|x|y|radius|pixelSize|pointSize|lineWidth|letterSpacing|wordSpacing|"
                      r"duration|interval|opacity|weight|minimumWidth|maximumWidth|minimumHeight|maximumHeight|lineHeight|"
                      r"cellWidth|cellHeight|columnSpacing|rowSpacing|maximumLineCount|minimumPixelSize))\s*:\s*([^\n;}]*)")
# the same property names assigned in JavaScript (a handler or onPaint: `c.lineWidth = 3`); `==`/`===` comparisons are excluded
ASSIGN = re.compile(r"(?<![\w])(?:[A-Za-z_]\w*\.)?(margins|spacing|padding|width|height|implicitWidth|implicitHeight|x|y|radius|pixelSize|"
                    r"pointSize|lineWidth|letterSpacing|wordSpacing|duration|interval|opacity|lineHeight)\s*=(?!=)\s*([^\n;}]*)")
# the only seam-local multipliers Tokens.qml may hold: the desktop window is a multiple of Hyle spacing.16 (Hyle has no window token)
SEAM_MULTIPLIERS = {"windowWidth": {"6"}, "windowHeight": {"10"}}
FONT_LITERAL = re.compile(r"\bfont\.(family|bold|italic|weight|letterSpacing|capitalization)\s*:|\bfont\s*\{")
NUMBER = re.compile(r"(?<![\w.])\d+(?:\.\d+)?(?![\w.])")
NAMED = {"red", "green", "blue", "yellow", "orange", "purple", "pink", "lime", "olive", "teal", "cyan", "magenta", "maroon", "navy",
         "gold", "coral", "crimson", "tomato", "salmon", "khaki", "brown", "aqua", "fuchsia", "silver", "gray", "grey", "white", "black",
         "darkred", "darkgreen", "lightgreen", "lightblue", "violet", "indigo"}


def hex_to_rgb(h):
    h = h.lstrip("#")
    if len(h) == 8:
        h = h[2:]
    return tuple(int(h[i:i + 2], 16) / 255 for i in (0, 2, 4))


def read_colours(text):
    return dict(re.findall(r"readonly property color (\w+): \"(#[0-9A-Fa-f]{6,8})\"", text))


def hue_sat(value):
    r, g, b = hex_to_rgb(value)
    h, s, v = colorsys.rgb_to_hsv(r, g, b)
    return h * 360, s


def is_red_or_green(hue, sat):
    return sat > 0.25 and (hue < 30 or hue >= 330 or 75 <= hue < 165)


def strip_comment(line):
    return re.sub(r"//.*$", "", line)


def check_tree(qml, log):
    """Returns the list of violations for the QML tree at `qml` (so the selftest can aim it at a mutated copy)."""
    bad = []
    tokens_path = os.path.join(qml, "tokens", "Tokens.qml")
    hyle_path = os.path.join(qml, "tokens", "HyleTokens.qml")
    sha_path = os.path.join(qml, "tokens", "HyleTokens.qml.sha256")
    hyle_bytes = open(hyle_path, "rb").read()
    recorded = open(sha_path, encoding="utf-8").read().split()[0]
    actual = hashlib.sha256(hyle_bytes).hexdigest()
    if actual != recorded:
        bad.append(f"HyleTokens.qml sha256 {actual} differs from the recorded {recorded} (Hyle commit {HYLE_COMMIT}): the vendored file was edited")
    log(f"hyle: vendored HyleTokens.qml sha256 {actual[:16]}... equals the recorded one (Hyle commit {HYLE_COMMIT[:7]})")
    hyle_text = hyle_bytes.decode("utf-8")
    hyle_colours = read_colours(hyle_text)
    hyle_names = set(re.findall(r"readonly property \w+ (\w+):", hyle_text))
    if not hyle_colours:
        bad.append("HyleTokens.qml holds no colours: the check would be vacuous")
    risky = sorted(n for n, v in hyle_colours.items() if is_red_or_green(*hue_sat(v)))
    log(f"hyle: the vendored file holds {len(hyle_colours)} colours, {len(risky)} of them red or green (allowed to exist, forbidden to bind)")

    text = open(tokens_path, encoding="utf-8").read()
    code = "\n".join(strip_comment(l) for l in text.splitlines())
    bindings = re.findall(r"readonly property color (\w+):\s*HyleTokens\.(\w+)\s*$", code, re.M)
    all_colour_props = re.findall(r"property color (\w+):", code)
    if len(bindings) != len(all_colour_props):
        bad.append("Tokens.qml has a colour property that is not a plain reference to HyleTokens: " +
                   ", ".join(sorted(set(all_colour_props) - {b[0] for b in bindings})))
    if re.search(r"[\"']#[0-9A-Fa-f]{3,8}[\"']", code) or re.search(r"Qt\.(rgba|hsla|hsva|lighter|darker|tint)\(", code):
        bad.append("Tokens.qml holds a colour literal or colour arithmetic: it must bind by reference to HyleTokens")
    for m in re.finditer(r"^\s*(?:readonly )?property (real|int|var|color) (\w+):\s*(.+?)\s*$", code, re.M):
        if "HyleTokens." not in m.group(3):
            bad.append(f"Tokens.{m.group(2)} is bound to '{m.group(3)}', not to a HyleTokens value")
            continue
        rest = re.sub(r"HyleTokens\.\w+", "", m.group(3))
        for num in NUMBER.findall(rest):
            if num not in SEAM_MULTIPLIERS.get(m.group(2), set()):
                bad.append(f"Tokens.{m.group(2)} = '{m.group(3)}' carries the numeric literal {num}: a binding must be a pure HyleTokens reference")
    for ref in re.findall(r"HyleTokens\.(\w+)", code):
        if ref not in hyle_names:
            bad.append(f"Tokens.qml names HyleTokens.{ref}, which the vendored file does not define")
    resolved = {}
    for name, ref in bindings:
        if FORBIDDEN_BINDINGS.search(ref):
            bad.append(f"Tokens.{name} binds HyleTokens.{ref}: a red, green or signal token (Invariant 6)")
        value = hyle_colours.get(ref)
        if value is None:
            bad.append(f"Tokens.{name} binds HyleTokens.{ref}, which is not a colour in the vendored file")
            continue
        resolved[name] = value
        hue, sat = hue_sat(value)
        if is_red_or_green(hue, sat):
            bad.append(f"Tokens.{name} = HyleTokens.{ref} {value} is a saturated red or green (hue {hue:.0f}, saturation {sat:.2f})")
    if resolved.get("violet", "").lower() != "#ff8e7bff":
        bad.append(f"Tokens.violet resolves to {resolved.get('violet')}, must be #8E7BFF (Hyle accent.violet)")
    if resolved.get("cyan", "").lower() != "#ff35e0ff":
        bad.append(f"Tokens.cyan resolves to {resolved.get('cyan')}, must be #35E0FF (Hyle provenance.cloud)")
    log(f"tokens: {len(bindings)} colour tokens bound by reference to HyleTokens ({', '.join(sorted(resolved))}); semantic pair resolves exactly")
    log("tokens: no BOUND colour token is a Hyle red/green/signal token or has a red or green hue at saturation > 0.25")
    shapes = dict(re.findall(r"readonly property string (shape\w+): \"([\w-]+)\"", text))
    distinct = {k: v for k, v in shapes.items() if k != "shapeNone"}
    if len(set(distinct.values())) != len(distinct):
        bad.append(f"two meanings share a shape: {distinct}")
    log(f"tokens: {len(distinct)} meanings, {len(set(distinct.values()))} distinct shapes")

    scanned = 0
    tokdir = os.path.join(qml, "tokens")
    for base, dirs, names in os.walk(qml):
        for n in names:
            path = os.path.join(base, n)
            if os.path.dirname(path) == tokdir or not n.endswith((".qml", ".js")):
                continue
            scanned += 1
            rel = os.path.relpath(path, os.path.dirname(qml))
            for i, line in enumerate(open(path, encoding="utf-8").read().splitlines(), 1):
                code = strip_comment(line)
                if re.search(r"[\"']#[0-9A-Fa-f]{3,8}[\"']", code):
                    bad.append(f"{rel}:{i}: a colour literal outside the token files")
                if re.search(r"Qt\.(rgba|hsla|hsva|lighter|darker|tint)\(", code):
                    bad.append(f"{rel}:{i}: colour arithmetic outside the token files")
                for m in re.finditer(r"\bcolor:\s*\"([A-Za-z]+)\"", code):
                    if m.group(1).lower() in NAMED:
                        bad.append(f"{rel}:{i}: named colour '{m.group(1)}' outside the token files")
                if re.search(r"\bHyleTokens\b", code):
                    bad.append(f"{rel}:{i}: a page names HyleTokens directly; it must go through the Tokens seam")
                conversion = n == "Main.qml" and re.fullmatch(r"\s*Tokens\.gu = units\.gu\(1\)\s*", code)
                if re.search(r"\bunits\.(gu|dp)\(", code) and not conversion:
                    bad.append(f"{rel}:{i}: grid-unit arithmetic outside the seam (only Main.qml's 'Tokens.gu = units.gu(1)' converts units)")
                if re.search(r"\bTokens\.gu\b", code) and not conversion:
                    bad.append(f"{rel}:{i}: Tokens.gu used by a page; use a spacing token (grid-unit arithmetic outside the seam)")
                if FONT_LITERAL.search(code):
                    bad.append(f"{rel}:{i}: a font family, weight or tracking set in a page; the seam owns typography")
                for m in list(GEOMETRY.finditer(code)) + list(ASSIGN.finditer(code)):
                    name, rhs = m.group(1), m.group(2)
                    allowed = {"0", "1"} if name == "opacity" else {"0"}
                    for num in NUMBER.findall(rhs):
                        if num not in allowed:
                            bad.append(f"{rel}:{i}: numeric literal {num} in '{name}: {rhs.strip()}' bypasses the token seam")
    if scanned < 8:
        bad.append(f"only {scanned} QML/JS files scanned: the literal check would be vacuous")
    log(f"tokens: {scanned} QML/JS files scanned for colour, size, font and duration literals outside the token files")
    return bad


def selftest():
    """Mutate a copy of the tree and prove each violation is reported (the check has bite)."""
    import shutil
    import tempfile
    failures = []

    def mutate(label, relpath, fn, expect):
        with tempfile.TemporaryDirectory() as tmp:
            dst = os.path.join(tmp, "qml")
            shutil.copytree(QML, dst)
            path = os.path.join(dst, relpath)
            old = open(path, encoding="utf-8").read()
            new = fn(old)
            assert new != old, f"selftest mutation '{label}' changed nothing"
            open(path, "w", encoding="utf-8").write(new)
            got = check_tree(dst, lambda _: None)
            if not any(expect in b for b in got):
                failures.append(f"{label}: expected a violation containing '{expect}', got {got}")
            else:
                print(f"selftest: {label}: reported")

    imp = 'import "tokens"'
    tk = os.path.join("tokens", "Tokens.qml")
    mutate("page margin literal", "BorrowPage.qml", lambda t: t.replace("margins: Tokens.space", "margins: 10", 1), "numeric literal 10")
    mutate("page pixelSize literal", "StatusPage.qml", lambda t: t.replace("font.pixelSize: Tokens.fontBody", "font.pixelSize: 17", 1), "numeric literal 17")
    mutate("page colour literal", "PairPage.qml", lambda t: t.replace(imp, imp + '\nRectangle { color: "#112233" }', 1), "colour literal")
    mutate("page units.gu", "PeersPage.qml", lambda t: t.replace("spacing: Tokens.space", "spacing: units.gu(1)", 1), "grid-unit arithmetic")
    mutate("page Tokens.gu", "LedgerPage.qml", lambda t: t.replace("spacing: Tokens.space", "spacing: Tokens.gu", 1), "Tokens.gu used by a page")
    mutate("page animation duration", "LedgerPage.qml", lambda t: t.replace(imp, imp + "\nNumberAnimation { duration: 200 }", 1), "numeric literal 200")
    mutate("page font family", "StatusHeader.qml", lambda t: t.replace(imp, imp + '\nText { font.family: "Foo" }', 1), "font family")
    mutate("page imports Hyle directly", "Glyph.qml", lambda t: t.replace("Tokens.text", "HyleTokens.colorTextPrimary", 1), "names HyleTokens directly")
    mutate("vendored file edited", os.path.join("tokens", "HyleTokens.qml"), lambda t: t.replace("#ff8e7bff", "#ff8e7bfe", 1), "sha256")
    mutate("Tokens binds a Hyle red", tk, lambda t: t.replace("HyleTokens.colorTextSecondary", "HyleTokens.colorFeedbackDanger", 1), "red, green or signal")
    mutate("Tokens binds a Hyle green", tk, lambda t: t.replace("HyleTokens.colorBorderStrong", "HyleTokens.colorProvenanceNative", 1), "red, green or signal")
    mutate("Tokens literal colour", tk, lambda t: t.replace("HyleTokens.colorBackgroundSurface", '"#221F33"', 1), "not a plain reference")
    mutate("Tokens literal size", tk, lambda t: t.replace("HyleTokens.spacing2 * scale", "8 * scale", 1), "not to a HyleTokens value")
    mutate("Tokens multiplier literal", tk, lambda t: t.replace("HyleTokens.spacing2 * scale", "HyleTokens.spacing2 * 1.25 * scale", 1), "numeric literal 1.25")
    mutate("Tokens window multiplier drift", tk, lambda t: t.replace("spacing16 * 6 * scale", "spacing16 * 7 * scale", 1), "numeric literal 7")
    mutate("Glyph JS lineWidth literal", "Glyph.qml", lambda t: t.replace("c.lineWidth = Math.max(Tokens.borderThin, width * Tokens.glyphStroke)", "c.lineWidth = 3", 1), "numeric literal 3")
    mutate("pair drifts", tk, lambda t: t.replace("HyleTokens.colorPaletteAccentViolet", "HyleTokens.colorPaletteAccentVioletDeep", 1), "must be #8E7BFF")
    for f in failures:
        print("SELFTEST FAILURE: " + f)
    print("check_tokens selftest: " + ("FAILED" if failures else "OK"))
    return 1 if failures else 0


def main():
    if "--selftest" in sys.argv[1:]:
        return selftest()
    for name, value in (("red", "#E02020"), ("green", "#20C040")):
        assert is_red_or_green(*hue_sat(value)), f"the red/green predicate missed {name}"
    bad = check_tree(QML, print)
    for b in bad:
        print("VIOLATION: " + b)
    print("check_tokens: " + ("FAILED" if bad else "OK"))
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
