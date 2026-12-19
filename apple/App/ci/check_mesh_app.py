#!/usr/bin/env python3
"""Source guard of the iPhone/iPad requester (s3-apple-app). Python 3 standard library only. Run as: python3 -I check_mesh_app.py [--selftest] [--root DIR]

Rules (E0, no Apple toolchain needed). Over apple/App and apple/AsomMesh, ignoring apple/App/ci (the guards themselves name the banned words) and build output:
  M1  no WatchConnectivity and no WCSession anywhere (OD-S3-12: the watch relay is deferred; WCSession may route through Apple's servers, an unledgerable egress).
  M2  no listener, no browser, no discovery in the app: NWListener, NWBrowser, NetService, NSNetServiceBrowser, Bonjour, `import Network` (the app reaches the network only
      through the AsomMesh transport target), and no NSBonjourServices key in project.yml.
  M3  no CloudKit, App Attest, DeviceCheck, push registration, and no telemetry or analytics SDK name.
  M4  no loopback path in the app sources: no `127.0.0.1`, `localhost`, `::1`, and no `meshPlusLoopbackForTests` (the production address policy is the only one the app has).
  M8  project.yml links Crypto, SwiftASN1 and X509 directly (X509 needs the Crypto framework scheduled).
  M5  project.yml: NSCameraUsageDescription and NSLocalNetworkUsageDescription are present; NSBonjourServices is not; the AsomMesh local package is a dependency of AsomMobile
      and its products are only AsomMeshCore, AsomMeshClient and AsomMeshTransport (never the conformance runner).
  M6  the requester's caller package is the literal `self-ui:ios`, and the pairing code view is blurred when captured (`blurWhenCaptured` on the code).
  M7  the mesh screens never use red or green as a meaning (the colour guard check_apple_hyle.py covers literals; here: no `.red`/`.green`/`systemRed`/`systemGreen` in iOS/).
Exit 0 when clean, 1 on any violation, 2 on a usage error.
"""
import os
import re
import shutil
import sys
import tempfile

SKIP_DIRS = {"ci", "build", "DerivedData", ".build", "Generated", "Vendor", ".git"}
TEXT_EXT = (".swift", ".yml", ".plist", ".json", ".py", ".sh", ".md", ".kts", ".kt")

M1 = re.compile(r"WatchConnectivity|WCSession")
M2 = [
    ("NWListener", re.compile(r"\bNWListener\b")),
    ("NWBrowser", re.compile(r"\bNWBrowser\b")),
    ("NetService", re.compile(r"\bNetService\w*\b|\bNSNetService\w*\b")),
    ("Bonjour", re.compile(r"\bBonjour\b|NSBonjourServices")),
    ("import Network", re.compile(r"^\s*(?:@\w+\s+)*import\s+Network\b", re.M)),
]
M3 = [
    ("CloudKit", re.compile(r"\bCloudKit\b|\bCKContainer\b")),
    ("App Attest", re.compile(r"\bDCAppAttestService\b|\bAppAttest\b")),
    ("DeviceCheck", re.compile(r"\bDeviceCheck\b|\bDCDevice\b")),
    ("push", re.compile(r"registerForRemoteNotifications|\bUNUserNotificationCenter\b|\bPushKit\b")),
    ("telemetry SDK", re.compile(r"(?i)firebase|crashlytics|sentry|amplitude|mixpanel|appcenter|posthog|segment\.io")),
]
M4 = re.compile(r"127\.0\.0\.1|\blocalhost\b|\[::1\]|meshPlusLoopbackForTests|allowsLoopback")
M7 = re.compile(r"\.\s*(?:red|green|systemRed|systemGreen)\b|\bColor\s*\.\s*(?:red|green)\b")


def files(root, rel):
    base = os.path.join(root, rel)
    for dirpath, dirs, names in os.walk(base):
        dirs[:] = [d for d in dirs if d not in SKIP_DIRS]
        for n in sorted(names):
            if n.endswith(TEXT_EXT):
                yield os.path.join(dirpath, n)


def read(p):
    with open(p, "r", encoding="utf-8", errors="replace") as f:
        return f.read()


def check(root):
    problems = []
    trees = [os.path.join("apple", "App"), os.path.join("apple", "AsomMesh")]
    for t in trees:
        if not os.path.isdir(os.path.join(root, t)):
            return ["%s is missing" % t]
    for t in trees:
        for p in files(root, t):
            rel = os.path.relpath(p, root)
            text = read(p)
            for m in M1.finditer(text):
                problems.append("M1 %s:%d WatchConnectivity/WCSession" % (rel, text.count("\n", 0, m.start()) + 1))
            if t.endswith("App") and p.endswith((".swift", ".yml", ".plist")):
                for label, rx in M2:
                    for m in rx.finditer(text):
                        problems.append("M2 %s:%d %s" % (rel, text.count("\n", 0, m.start()) + 1, label))
                for label, rx in M3:
                    for m in rx.finditer(text):
                        problems.append("M3 %s:%d %s" % (rel, text.count("\n", 0, m.start()) + 1, label))
    # the AsomMesh package's own guards (guards.sh) hold M2 for its sources; here M3 and M1 only
    for p in files(root, os.path.join("apple", "AsomMesh", "Sources")):
        text = read(p)
        rel = os.path.relpath(p, root)
        for label, rx in M3:
            for m in rx.finditer(text):
                problems.append("M3 %s:%d %s" % (rel, text.count("\n", 0, m.start()) + 1, label))
    app_src = [os.path.join("apple", "App", d) for d in ("iOS", "Shared")]
    for d in app_src:
        for p in files(root, d):
            if not p.endswith(".swift"):
                continue
            text = read(p)
            rel = os.path.relpath(p, root)
            for m in M4.finditer(text):
                problems.append("M4 %s:%d loopback path (%s)" % (rel, text.count("\n", 0, m.start()) + 1, m.group(0)))
    for p in files(root, os.path.join("apple", "App", "iOS")):
        if p.endswith(".swift"):
            text = read(p)
            for m in M7.finditer(text):
                problems.append("M7 %s:%d red/green" % (os.path.relpath(p, root), text.count("\n", 0, m.start()) + 1))
    # M5
    py = os.path.join(root, "apple", "App", "project.yml")
    if not os.path.isfile(py):
        problems.append("M5 apple/App/project.yml is missing")
    else:
        y = read(py)
        for key in ("NSCameraUsageDescription", "NSLocalNetworkUsageDescription"):
            if key not in y:
                problems.append("M5 project.yml has no %s" % key)
        if "NSBonjourServices" in y:
            problems.append("M5 project.yml declares NSBonjourServices (the app never browses)")
        if not re.search(r"^\s{2}AsomMesh:\s*\n\s{4}path:\s*\.\./AsomMesh\s*$", y, re.M):
            problems.append("M5 project.yml does not declare the local package AsomMesh (path ../AsomMesh)")
        products = set(re.findall(r"package:\s*AsomMesh\s*\n\s*product:\s*(\w+)", y))
        if not {"AsomMeshCore", "AsomMeshClient", "AsomMeshTransport"} <= products:
            problems.append("M5 AsomMobile does not link AsomMeshCore, AsomMeshClient and AsomMeshTransport (found %s)" % sorted(products))
        extra = products - {"AsomMeshCore", "AsomMeshClient", "AsomMeshTransport", "AsomMeshIdentity"}
        if extra:
            problems.append("M5 project.yml links products that are not for the app: %s" % sorted(extra))
        # M8: Crypto must be a direct dependency of the app (X509 links it on every platform; see project.yml)
        for pkg, prod in (("swift-crypto", "Crypto"), ("swift-asn1", "SwiftASN1"), ("swift-certificates", "X509")):
            if not re.search(r"package:\s*%s\s*\n\s*product:\s*%s\b" % (pkg, prod), y):
                problems.append("M8 project.yml does not link %s from %s directly (Xcode never builds the Crypto framework X509 needs)" % (prod, pkg))
    # M6
    ctl = os.path.join(root, "apple", "App", "iOS", "MeshController.swift")
    views = os.path.join(root, "apple", "App", "iOS", "MeshViews.swift")
    if not os.path.isfile(ctl) or 'callerPkg = "self-ui:ios"' not in read(ctl):
        problems.append('M6 MeshController.swift does not set callerPkg = "self-ui:ios"')
    if not os.path.isfile(views) or not re.search(r'accessibilityIdentifier\("mesh\.sas"\)\s*\n\s*\.blurWhenCaptured\(\)', read(views)):
        problems.append("M6 the pairing code is not blurred when captured")
    return problems


def selftest():
    ok = True
    with tempfile.TemporaryDirectory() as tmp:
        def put(rel, text):
            p = os.path.join(tmp, rel)
            os.makedirs(os.path.dirname(p), exist_ok=True)
            with open(p, "w", encoding="utf-8") as f:
                f.write(text)

        def clean():
            shutil.rmtree(os.path.join(tmp, "apple"), ignore_errors=True)
            put("apple/App/project.yml", "packages:\n  AsomMesh:\n    path: ../AsomMesh\ntargets:\n  AsomMobile:\n    dependencies:\n      - package: AsomMesh\n        product: AsomMeshCore\n"
                "      - package: AsomMesh\n        product: AsomMeshClient\n      - package: AsomMesh\n        product: AsomMeshTransport\n"
                "      - package: swift-crypto\n        product: Crypto\n      - package: swift-asn1\n        product: SwiftASN1\n      - package: swift-certificates\n        product: X509\n"
                "    info:\n      properties:\n        NSCameraUsageDescription: x\n        NSLocalNetworkUsageDescription: y\n")
            put("apple/App/iOS/MeshController.swift", 'static let callerPkg = "self-ui:ios"\n')
            put("apple/App/iOS/MeshViews.swift", 'Text(code)\n    .accessibilityIdentifier("mesh.sas")\n    .blurWhenCaptured()\n')
            put("apple/App/Shared/Screens.swift", "import SwiftUI\n")
            put("apple/AsomMesh/Sources/AsomMeshCore/A.swift", "// nothing\n")

        clean()
        base = check(tmp)
        if base:
            print("selftest: the clean tree failed: %s" % base)
            ok = False
        mutations = [
            ("M1", "apple/App/iOS/X.swift", "import WatchConnectivity\n"),
            ("M1", "apple/AsomMesh/Sources/AsomMeshCore/B.swift", "let s = WCSession.default\n"),
            ("M2", "apple/App/iOS/X.swift", "let l = NWListener\n"),
            ("M2", "apple/App/iOS/X.swift", "import Network\n"),
            ("M3", "apple/App/iOS/X.swift", "import CloudKit\n"),
            ("M3", "apple/App/iOS/X.swift", "import FirebaseCore\n"),
            ("M4", "apple/App/iOS/X.swift", 'let a = "127.0.0.1"\n'),
            ("M4", "apple/App/Shared/X.swift", "let p = AddressPolicy.meshPlusLoopbackForTests()\n"),
            ("M7", "apple/App/iOS/X.swift", "Text(\"x\").foregroundStyle(.green)\n"),
        ]
        for rule, rel, text in mutations:
            clean()
            put(rel, text)
            got = [p for p in check(tmp) if p.startswith(rule + " ")]
            if not got:
                print("selftest: %s was not caught for %r" % (rule, text.strip()))
                ok = False
        clean()
        put("apple/App/project.yml", read(os.path.join(tmp, "apple/App/project.yml")).replace("NSCameraUsageDescription: x\n", ""))
        if not any(p.startswith("M5") for p in check(tmp)):
            print("selftest: M5 (camera key) was not caught")
            ok = False
        clean()
        put("apple/App/project.yml", read(os.path.join(tmp, "apple/App/project.yml")).replace("      - package: swift-crypto\n        product: Crypto\n", ""))
        if not any(p.startswith("M8") for p in check(tmp)):
            print("selftest: M8 (Crypto product) was not caught")
            ok = False
        clean()
        put("apple/App/project.yml", read(os.path.join(tmp, "apple/App/project.yml")) + "        NSBonjourServices: [x]\n")
        if not any(p.startswith("M5") for p in check(tmp)):
            print("selftest: M5 (bonjour) was not caught")
            ok = False
        clean()
        put("apple/App/iOS/MeshViews.swift", 'Text(code)\n    .accessibilityIdentifier("mesh.sas")\n')
        if not any(p.startswith("M6") for p in check(tmp)):
            print("selftest: M6 (blur) was not caught")
            ok = False
        clean()
        put("apple/App/ci/guard_words.py", "WCSession NWListener\n")
        if check(tmp):
            print("selftest: apple/App/ci must be skipped")
            ok = False
    print("selftest ok" if ok else "SELFTEST FAIL")
    return 0 if ok else 1


def main(argv):
    if "--selftest" in argv:
        return selftest()
    root = os.getcwd()
    if "--root" in argv:
        root = argv[argv.index("--root") + 1]
    problems = check(root)
    for p in problems:
        print(p)
    if problems:
        print("check_mesh_app: %d violation(s)" % len(problems))
        return 1
    print("check_mesh_app: ok (no WatchConnectivity/WCSession, no listener or browser, no CloudKit/App Attest/telemetry, no loopback path, plist keys, caller package, blur)")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
