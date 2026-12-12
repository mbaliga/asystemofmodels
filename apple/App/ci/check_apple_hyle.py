#!/usr/bin/env python3
"""Guard for apple/App (step 1). Python 3 standard library only. Run as: python3 -I check_apple_hyle.py [--selftest] [--root DIR]

Rules, over apple/App:
  R1  every file in HYLE_VENDOR.json exists, matches its sha256, and the expected six files are exactly the listed set;
      schema and hyleCommit are the pinned values.
  R2  no hex or RGB colour literal in Shared/, iOS/, Watch/ (the seam file HyleSeam.swift is exempt; Vendor/ is not scanned).
  R3  no red/green/smog Hyle token is referenced in Shared/, iOS/, Watch/ (seam included).
  R4  colorPaletteAccentViolet and colorPaletteProvenanceCloud appear only in ProvenanceBadge.swift.
  R5  networking APIs (URLSession, NWConnection, Network (import), CFNetwork, WatchConnectivity, URLRequest and friends)
      are banned in apple/App Shared, iOS, Watch, Tests, UITests AND in apple/AsomModels/Sources outside
      apple/AsomModels/Sources/AsomModels/Download/. They are allowed ONLY in that Download directory, where in addition:
        R5a every URLSession construction goes through the ledgered delegate (`URLSession(configuration: X, delegate: transfer,`)
            and a `LedgeredTransfer` URLSessionDataDelegate class exists; no URLSession.shared;
        R5b no background URLSession (URLSessionConfiguration.background, backgroundSessionConfiguration), no
            downloadTask/uploadTask/webSocketTask, no completion-handler dataTask, no async data(from:)/download(from:) helpers
            (they bypass the per-hop delegate);
        R5c WatchConnectivity is banned everywhere (OD-S2-3).
  R6  apple/App/Resources/catalogue.starter.v1.json is a byte-for-byte copy of fixtures/catalogue.starter.v1.json (sha256 equal).
Exit 0 when clean, 1 on any violation, 2 on usage or internal error.
"""
import hashlib
import json
import os
import re
import sys
import tempfile

HYLE_COMMIT = "f2d9d474823500ae77378858d1786e1fa13b3df7"
SCHEMA = "asom.hyle-vendor/1"
EXPECTED_DESTS = sorted([
    "apple/App/Vendor/Hyle/HyleTokens.swift",
    "apple/App/Vendor/Hyle/Fonts/HyleGroteskClassic-Regular.ttf",
    "apple/App/Vendor/Hyle/Fonts/HyleGroteskClassic-Medium.ttf",
    "apple/App/Vendor/Hyle/Fonts/HyleGroteskClassic-Bold.ttf",
    "apple/App/Vendor/Hyle/Fonts/HyleGroteskClassic-Light.ttf",
    "apple/App/Vendor/Hyle/Fonts/LICENSE-NOTE.txt",
])

UI_DIRS = ["Shared", "iOS", "Watch"]
NETWORK_DIRS = ["Shared", "iOS", "Watch", "Tests", "UITests"]
MODELS_SRC = os.path.join("apple", "AsomModels", "Sources", "AsomModels")
DOWNLOAD_SUBDIR = "Download"
BUNDLED_CATALOGUE = os.path.join("apple", "App", "Resources", "catalogue.starter.v1.json")
FIXTURE_CATALOGUE = os.path.join("fixtures", "catalogue.starter.v1.json")
SEAM_FILE = "HyleSeam.swift"
BADGE_FILE = "ProvenanceBadge.swift"

COLOUR_LITERALS = [
    ("hex literal 0x", re.compile(r"\b0[xX][0-9A-Fa-f]{6,8}\b")),
    ("hex colour #RRGGBB", re.compile(r"#[0-9A-Fa-f]{6}(?:[0-9A-Fa-f]{2})?\b")),
    ("Color(red:", re.compile(r"\bColor\s*\(\s*(?:\.sRGB[A-Za-z]*\s*,\s*)?red\s*:")),
    ("Color(.sRGB", re.compile(r"\bColor\s*\(\s*\.(?:sRGB|displayP3|sRGBLinear)")),
    ("UIColor(red:", re.compile(r"\bUIColor\s*\(\s*red\s*:")),
    ("NSColor(red:", re.compile(r"\bNSColor\s*\(\s*(?:srgbRed|calibratedRed|deviceRed|red)\s*:")),
    ("Color(white:", re.compile(r"\b(?:Color|UIColor|NSColor)\s*\(\s*white\s*:")),
    ("Color(hue:", re.compile(r"\b(?:Color|UIColor)\s*\(\s*hue\s*:")),
    ("system red/green colour", re.compile(r"\b(?:Color|UIColor|NSColor)\s*\.\s*(?:red|green|systemRed|systemGreen)\b|[(,:]\s*\.(?:red|green)\b")),
]

FORBIDDEN_TOKENS = [
    "colorPaletteSignalDanger",
    "colorPaletteSignalSuccess",
    "colorPaletteProvenanceNative",
    "colorPaletteMaterialSmog",
    "colorFeedbackDanger",
    "colorFeedbackSuccess",
    "colorProvenanceNative",
]
FORBIDDEN_TOKEN_RE = re.compile(
    r"\b(?:" + "|".join(FORBIDDEN_TOKENS) + r")\b|\bcolor\w*(?:SignalDanger|SignalSuccess|Smog)\b"
)

BADGE_ONLY_TOKENS = re.compile(r"\b(?:colorPaletteAccentViolet\w*|colorPaletteProvenanceCloud|colorProvenanceCloud)\b")

NETWORK_APIS = [
    ("URLSession", re.compile(r"\bURLSession\w*\b")),
    ("URLRequest", re.compile(r"\bURLRequest\b")),
    ("NWConnection", re.compile(r"\bNWConnection\b")),
    ("NWListener", re.compile(r"\bNWListener\b")),
    ("NWPathMonitor", re.compile(r"\bNWPathMonitor\b")),
    ("import Network", re.compile(r"^\s*(?:@\w+\s+)*import\s+Network\b", re.M)),
    ("CFNetwork", re.compile(r"\bCFNetwork\b|\bCFHTTP\w*\b|\bCFReadStream\w*\b")),
    ("WatchConnectivity", re.compile(r"\bWatchConnectivity\b|\bWCSession\b")),
    ("remote contents API", re.compile(r"\b(?:Data|String|NSData)\s*\(\s*contentsOf\s*:(?!\s*\w*[uU]rl\b)")),
    ("dataTask", re.compile(r"\.(?:dataTask|downloadTask|uploadTask|webSocketTask)\b")),
]


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def swift_files(app_dir, subdirs):
    for sub in subdirs:
        base = os.path.join(app_dir, sub)
        for dirpath, _dirs, names in os.walk(base):
            for name in sorted(names):
                if name.endswith(".swift"):
                    yield os.path.join(dirpath, name)


def read(path):
    with open(path, "r", encoding="utf-8") as fh:
        return fh.read()


def verify_vendor(root):
    """R1."""
    problems = []
    manifest = os.path.join(root, "apple", "App", "HYLE_VENDOR.json")
    try:
        with open(manifest, "r", encoding="utf-8") as fh:
            doc = json.load(fh)
    except (OSError, ValueError) as exc:
        return ["R1 cannot read HYLE_VENDOR.json: %s" % exc]
    if doc.get("schema") != SCHEMA:
        problems.append("R1 schema is %r, expected %r" % (doc.get("schema"), SCHEMA))
    if doc.get("hyleCommit") != HYLE_COMMIT:
        problems.append("R1 hyleCommit is %r, expected %s" % (doc.get("hyleCommit"), HYLE_COMMIT))
    entries = doc.get("files")
    if not isinstance(entries, list):
        return problems + ["R1 files is not a list"]
    dests = sorted(str(e.get("dest")) for e in entries if isinstance(e, dict))
    if dests != EXPECTED_DESTS:
        problems.append("R1 listed files differ from the expected set: %s" % dests)
    for entry in entries:
        if not isinstance(entry, dict):
            problems.append("R1 non-object entry in files")
            continue
        dest = entry.get("dest", "")
        want = entry.get("sha256", "")
        if entry.get("mode") != "verbatim":
            problems.append("R1 %s mode is %r, expected verbatim" % (dest, entry.get("mode")))
        if not re.fullmatch(r"[0-9a-f]{64}", str(want)):
            problems.append("R1 %s sha256 is not 64 lowercase hex" % dest)
            continue
        path = os.path.join(root, dest)
        if not os.path.isfile(path):
            problems.append("R1 %s is missing" % dest)
            continue
        got = sha256_file(path)
        if got != want:
            problems.append("R1 %s sha256 %s does not match %s" % (dest, got, want))
    return problems


def scan_ui(app_dir):
    """R2, R3, R4."""
    problems = []
    for path in swift_files(app_dir, UI_DIRS):
        name = os.path.basename(path)
        text = read(path)
        rel = os.path.relpath(path, app_dir)
        if name != SEAM_FILE:
            for label, rx in COLOUR_LITERALS:
                for m in rx.finditer(text):
                    line = text.count("\n", 0, m.start()) + 1
                    problems.append("R2 %s:%d colour literal (%s)" % (rel, line, label))
        for m in FORBIDDEN_TOKEN_RE.finditer(text):
            line = text.count("\n", 0, m.start()) + 1
            problems.append("R3 %s:%d forbidden red/green token %s" % (rel, line, m.group(0)))
        if name != BADGE_FILE:
            for m in BADGE_ONLY_TOKENS.finditer(text):
                line = text.count("\n", 0, m.start()) + 1
                problems.append("R4 %s:%d %s is allowed only in %s" % (rel, line, m.group(0), BADGE_FILE))
    return problems


def scan_network(app_dir):
    """R5."""
    problems = []
    for path in swift_files(app_dir, NETWORK_DIRS):
        text = read(path)
        rel = os.path.relpath(path, app_dir)
        for label, rx in NETWORK_APIS:
            for m in rx.finditer(text):
                line = text.count("\n", 0, m.start()) + 1
                problems.append("R5 %s:%d networking API (%s)" % (rel, line, label))
    return problems


WATCH_CONNECTIVITY = re.compile(r"\bWatchConnectivity\b|\bWCSession\b")

URLSESSION_CALL = re.compile(r"\bURLSession\s*\(")
LEDGERED_CONSTRUCTION = re.compile(r"\bURLSession\s*\(\s*configuration\s*:[^,()]+,\s*delegate\s*:\s*transfer\s*,")
LEDGERED_CLASS = re.compile(r"\bclass\s+LedgeredTransfer\b[^{]*\bURLSessionDataDelegate\b")

DOWNLOAD_BANS = [
    ("URLSession.shared", re.compile(r"\bURLSession\s*\.\s*shared\b")),
    ("background URLSessionConfiguration", re.compile(r"\bURLSessionConfiguration\s*\.\s*background\b")),
    ("backgroundSessionConfiguration", re.compile(r"\bbackgroundSessionConfiguration\b")),
    ("downloadTask/uploadTask/webSocketTask", re.compile(r"\.(?:downloadTask|uploadTask|webSocketTask)\b")),
    ("completion-handler dataTask", re.compile(r"\.dataTask\([^)\n]*completionHandler|\.dataTask\([^\n]*\)\s*\{")),
    ("async URLSession convenience API", re.compile(r"\.(?:data|bytes|download|upload)\(\s*(?:from|for)\s*:")),
]


def scan_models_network(root):
    """R5 for apple/AsomModels: banned outside Download/, constrained inside it (R5a, R5b, R5c)."""
    problems = []
    src = os.path.join(root, MODELS_SRC)
    if not os.path.isdir(src):
        return ["R5 %s is missing" % MODELS_SRC]
    constructions = 0
    has_ledgered_class = False
    for dirpath, _dirs, names in os.walk(src):
        in_download = os.path.relpath(dirpath, src).split(os.sep)[0] == DOWNLOAD_SUBDIR
        for name in sorted(names):
            if not name.endswith(".swift"):
                continue
            path = os.path.join(dirpath, name)
            text = read(path)
            rel = os.path.relpath(path, root)
            if not in_download:
                for label, rx in NETWORK_APIS:
                    for m in rx.finditer(text):
                        line = text.count("\n", 0, m.start()) + 1
                        problems.append("R5 %s:%d networking API outside Download/ (%s)" % (rel, line, label))
                continue
            for m in WATCH_CONNECTIVITY.finditer(text):
                line = text.count("\n", 0, m.start()) + 1
                problems.append("R5c %s:%d WatchConnectivity is banned (OD-S2-3)" % (rel, line))
            for label, rx in DOWNLOAD_BANS:
                for m in rx.finditer(text):
                    line = text.count("\n", 0, m.start()) + 1
                    problems.append("R5b %s:%d %s" % (rel, line, label))
            for m in URLSESSION_CALL.finditer(text):
                constructions += 1
                line = text.count("\n", 0, m.start()) + 1
                if not LEDGERED_CONSTRUCTION.match(text, m.start()):
                    problems.append("R5a %s:%d URLSession construction does not go through the ledgered delegate" % (rel, line))
            if LEDGERED_CLASS.search(text):
                has_ledgered_class = True
    if constructions and not has_ledgered_class:
        problems.append("R5a Download/ constructs a URLSession but defines no LedgeredTransfer: URLSessionDataDelegate class")
    return problems


def verify_catalogue_copy(root):
    """R6."""
    a = os.path.join(root, BUNDLED_CATALOGUE)
    b = os.path.join(root, FIXTURE_CATALOGUE)
    for path in (a, b):
        if not os.path.isfile(path):
            return ["R6 %s is missing" % os.path.relpath(path, root)]
    sa, sb = sha256_file(a), sha256_file(b)
    if sa != sb:
        return ["R6 %s sha256 %s differs from %s sha256 %s" % (BUNDLED_CATALOGUE, sa, FIXTURE_CATALOGUE, sb)]
    return []


def check(root):
    app_dir = os.path.join(root, "apple", "App")
    problems = verify_vendor(root)
    problems += scan_ui(app_dir)
    problems += scan_network(app_dir)
    problems += scan_models_network(root)
    problems += verify_catalogue_copy(root)
    return problems


# --------------------------------------------------------------------------- self test

def _write(path, text):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8") as fh:
        fh.write(text)


def _build_tree(root):
    """A minimal clean tree: real-shaped vendor files with hashes, clean sources."""
    contents = {}
    for dest in EXPECTED_DESTS:
        data = ("fixture for " + dest).encode("utf-8")
        path = os.path.join(root, dest)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "wb") as fh:
            fh.write(data)
        contents[dest] = hashlib.sha256(data).hexdigest()
    doc = {
        "schema": SCHEMA,
        "hyleCommit": HYLE_COMMIT,
        "files": [{"dest": d, "source": "x", "sha256": contents[d], "mode": "verbatim"} for d in EXPECTED_DESTS],
    }
    _write(os.path.join(root, "apple/App/HYLE_VENDOR.json"), json.dumps(doc))
    app = os.path.join(root, "apple/App")
    _write(os.path.join(app, "Shared", HYLE_SEAM_NAME), "let a = HyleTokens.Color.colorTextPrimary\n")
    _write(os.path.join(app, "Shared", BADGE_FILE), "let v = HyleTokens.Color.colorPaletteAccentViolet\nlet c = HyleTokens.Color.colorPaletteProvenanceCloud\n")
    _write(os.path.join(app, "Shared", "Screens.swift"), "import SwiftUI\nText(\"No network connections in step 1\")\n")
    _write(os.path.join(app, "iOS", "App.swift"), "import SwiftUI\n")
    _write(os.path.join(app, "Watch", "App.swift"), "import SwiftUI\n")
    _write(os.path.join(app, "Tests", "T.swift"), "import XCTest\n")
    _write(os.path.join(app, "UITests", "U.swift"), "import XCTest\n")
    models = os.path.join(root, MODELS_SRC)
    _write(os.path.join(models, "Catalogue.swift"), "import Foundation\nstruct C {}\n")
    _write(os.path.join(models, DOWNLOAD_SUBDIR, "Transfer.swift"), CLEAN_DOWNLOAD)
    _write(os.path.join(root, FIXTURE_CATALOGUE), "{\"version\":1}\n")
    _write(os.path.join(root, BUNDLED_CATALOGUE), "{\"version\":1}\n")
    return doc


HYLE_SEAM_NAME = SEAM_FILE

CLEAN_DOWNLOAD = """import Foundation
final class LedgeredTransfer: NSObject, URLSessionDataDelegate {}
func make(transfer: LedgeredTransfer) -> URLSession {
    let config = URLSessionConfiguration.default
    let queue = OperationQueue()
    return URLSession(configuration: config, delegate: transfer, delegateQueue: queue)
}
func request(url: URL) -> URLRequest { URLRequest(url: url) }
func task(session: URLSession, r: URLRequest) -> URLSessionDataTask { session.dataTask(with: r) }
"""


def selftest():
    failures = []

    def expect(name, root, prefix):
        got = check(root)
        if prefix is None:
            if got:
                failures.append("%s: expected clean, got %s" % (name, got))
        else:
            if not any(p.startswith(prefix) for p in got):
                failures.append("%s: expected a %s violation, got %s" % (name, prefix, got))

    with tempfile.TemporaryDirectory() as tmp:
        counter = [0]

        def fresh():
            counter[0] += 1
            root = os.path.join(tmp, "t%d" % counter[0])
            os.makedirs(root)
            _build_tree(root)
            return root

        app = lambda r: os.path.join(r, "apple", "App")

        expect("clean tree", fresh(), None)

        r = fresh()
        with open(os.path.join(r, "apple/App/Vendor/Hyle/HyleTokens.swift"), "ab") as fh:
            fh.write(b"tamper")
        expect("R1 hash tamper", r, "R1")

        r = fresh()
        os.remove(os.path.join(r, "apple/App/Vendor/Hyle/Fonts/LICENSE-NOTE.txt"))
        expect("R1 missing file", r, "R1")

        r = fresh()
        path = os.path.join(r, "apple/App/HYLE_VENDOR.json")
        doc = json.loads(read(path))
        doc["hyleCommit"] = "0" * 40
        _write(path, json.dumps(doc))
        expect("R1 wrong commit", r, "R1")

        for label, snippet in [
            ("0x literal", "let c = 0xFF8E7BFF\n"),
            ("#RRGGBB", "let c = \"#8E7BFF\"\n"),
            ("Color(red:", "let c = Color(red: 1, green: 0, blue: 0)\n"),
            ("UIColor(red:", "let c = UIColor(red: 1, green: 0, blue: 0, alpha: 1)\n"),
            ("Color.red", "let c = Color.red\n"),
            (".foregroundStyle(.green)", "x.foregroundStyle(.green)\n"),
        ]:
            r = fresh()
            _write(os.path.join(app(r), "iOS", "Bad.swift"), snippet)
            expect("R2 " + label, r, "R2")

        r = fresh()
        _write(os.path.join(app(r), "Shared", SEAM_FILE), "let c = 0xFF8E7BFF\n")
        expect("R2 seam is exempt from literals", r, None)

        for token in FORBIDDEN_TOKENS:
            r = fresh()
            _write(os.path.join(app(r), "Shared", "Bad.swift"), "let c = HyleTokens.Color.%s\n" % token)
            expect("R3 " + token + " in a view", r, "R3")
        r = fresh()
        _write(os.path.join(app(r), "Shared", SEAM_FILE), "let c = HyleTokens.Color.colorPaletteSignalDanger\n")
        expect("R3 in the seam", r, "R3")

        r = fresh()
        _write(os.path.join(app(r), "Shared", "Bad.swift"), "let c = HyleTokens.Color.colorPaletteAccentViolet\n")
        expect("R4 violet outside the badge", r, "R4")
        r = fresh()
        _write(os.path.join(app(r), "Watch", "Bad.swift"), "let c = HyleTokens.Color.colorPaletteProvenanceCloud\n")
        expect("R4 cloud outside the badge", r, "R4")

        for label, snippet in [
            ("URLSession", "let s = URLSession.shared\n"),
            ("URLRequest", "var q = URLRequest(url: u)\n"),
            ("NWConnection", "let c: NWConnection\n"),
            ("import Network", "import Network\n"),
            ("CFNetwork", "import CFNetwork\n"),
            ("WatchConnectivity", "import WatchConnectivity\n"),
            ("WCSession", "let s = WCSession.default\n"),
            ("dataTask", "s.dataTask(with: u)\n"),
        ]:
            for sub in ("Shared", "Tests"):
                r = fresh()
                _write(os.path.join(app(r), sub, "Bad.swift"), snippet)
                expect("R5 %s in %s" % (label, sub), r, "R5")

        r = fresh()
        _write(os.path.join(app(r), "Shared", "Ok.swift"), "Text(\"No network connections\")  // Network words in prose are fine\n")
        expect("R5 prose is not an API", r, None)

        # R5, S2 form: networking is allowed only in AsomModels Download/, with constraints.
        models = lambda r: os.path.join(r, MODELS_SRC)
        for label, snippet in [
            ("URLSession", "let s: URLSession\n"),
            ("URLRequest", "var q = URLRequest(url: u)\n"),
            ("dataTask", "s.dataTask(with: u)\n"),
            ("import Network", "import Network\n"),
        ]:
            r = fresh()
            _write(os.path.join(models(r), "Elsewhere.swift"), snippet)
            expect("R5 %s in AsomModels outside Download/" % label, r, "R5")
        r = fresh()
        _write(os.path.join(models(r), DOWNLOAD_SUBDIR, "Extra.swift"), "func f(u: URL) -> URLRequest { URLRequest(url: u) }\n")
        expect("R5 networking in Download/ is allowed", r, None)
        r = fresh()
        _write(os.path.join(app(r), "iOS", "Net.swift"), "func f(u: URL) -> URLRequest { URLRequest(url: u) }\n")
        expect("R5 networking in the app target stays banned", r, "R5")

        for label, snippet, prefix in [
            ("URLSession.shared", "let s = URLSession.shared\n", "R5b"),
            ("background configuration", "let c = URLSessionConfiguration.background(withIdentifier: \"x\")\n", "R5b"),
            ("backgroundSessionConfiguration", "let c = URLSessionConfiguration.backgroundSessionConfiguration(\"x\")\n", "R5b"),
            ("downloadTask", "let t = s.downloadTask(with: r)\n", "R5b"),
            ("completion dataTask", "let t = s.dataTask(with: r, completionHandler: { _, _, _ in })\n", "R5b"),
            ("trailing-closure dataTask", "let t = s.dataTask(with: r) { _, _, _ in }\n", "R5b"),
            ("async data(from:)", "let (d, _) = try await s.data(from: u)\n", "R5b"),
            ("session without delegate", "let s = URLSession(configuration: .default)\n", "R5a"),
            ("session with another delegate", "let s = URLSession(configuration: c, delegate: other, delegateQueue: q)\n", "R5a"),
            ("WatchConnectivity", "import WatchConnectivity\n", "R5c"),
            ("WCSession", "let s = WCSession.default\n", "R5c"),
        ]:
            r = fresh()
            _write(os.path.join(models(r), DOWNLOAD_SUBDIR, "Bad.swift"), snippet)
            expect("R5 Download/ %s" % label, r, prefix)
        r = fresh()
        _write(os.path.join(models(r), DOWNLOAD_SUBDIR, "Transfer.swift"), "import Foundation\nlet s = URLSession(configuration: c, delegate: transfer, delegateQueue: q)\n")
        expect("R5a construction without a LedgeredTransfer class", r, "R5a")

        # R6
        r = fresh()
        _write(os.path.join(r, BUNDLED_CATALOGUE), "{\"version\":1, \"x\":0}\n")
        expect("R6 catalogue copy differs", r, "R6")
        r = fresh()
        os.remove(os.path.join(r, BUNDLED_CATALOGUE))
        expect("R6 catalogue copy missing", r, "R6")

    if failures:
        for f in failures:
            print("SELFTEST FAIL: " + f)
        return 1
    print("selftest ok: clean tree passes; negative controls fail as intended for R1, R2, R3, R4, R5 (incl. R5a, R5b, R5c) and R6")
    return 0


def main(argv):
    root = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", ".."))
    args = list(argv)
    if "--root" in args:
        i = args.index("--root")
        try:
            root = os.path.abspath(args[i + 1])
        except IndexError:
            print("--root needs a directory")
            return 2
        del args[i:i + 2]
    if args == ["--selftest"]:
        return selftest()
    if args:
        print(__doc__)
        return 2
    problems = check(root)
    if problems:
        for p in problems:
            print("FAIL " + p)
        print("check_apple_hyle: %d violation(s)" % len(problems))
        return 1
    print("check_apple_hyle: ok (vendor hashes, colour rules, token rules, networking only in AsomModels Download/ via the ledgered delegate, catalogue copy identical)")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
