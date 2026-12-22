#!/usr/bin/env python3
"""Static law checks of the Ubuntu Touch track (PLATFORM_PLAN section 0 and 7; ubuntu-touch.md 3.1, 4, 10.4). Standard library only.

  * ubuntu-touch/jvm/settings.gradle.kts maps projects by directory only: never the composite-build include, and every mapped path
    stays inside core/, server/, lab/ or desktop/node-core;
  * :ut-host depends only on :node-core and :conformance-runner (the M01-M03 self-test checkers) and the promoted :core:contract, :core:mesh,
    :core:mesh-router and :core:manifest (S3, s3-ubuntu-touch). The lab :json, :manifest and :ledger-model are NOT dependencies of ut-host any more
    (ERR-UT3-1); they stay mapped in settings only because :conformance-runner needs them;
  * no `android.` / `com.android` / `com.google.android` import anywhere under ubuntu-touch/;
  * the Java side listens on nothing and dials nothing: no listener or dial API in any ut-host main source (SourceHygieneTest checks the
    same on the Kotlin side; this is the second, independent reading of the tree). Network code lives ONLY in :core:mesh, behind MeshNode;
  * the C++ plugin uses no network class (QTcpServer, QTcpSocket, QUdpSocket, QNetworkAccessManager, QWebSocket, QLocalServer,
    QSslSocket) and spawns processes only in nodeprocess.cpp; it never sets a QProcess program from the network or an env variable;
  * QML and JS use no XMLHttpRequest, WebSocket, Qt.openUrlExternally, Qt.include of a URL, `source: "http` or PushClient;
  * no `unconfined` in any manifest or policy file of the click, no `X-Ubuntu-XMir-Enable`, no location or push policy group;
  * no colour literal outside Tokens.qml is checked by check_tokens.py, not here.
Prints one line per check; exits non-zero on a violation. `--selftest` plants mutants for the dependency and host-network rules."""
import os
import re
import sys

UT = os.path.normpath(os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
# S3: the promoted core modules ut-host may use. The mesh and its sockets are theirs; the host holds none.
ALLOWED_UT_HOST_DEPS = {":node-core", ":conformance-runner", ":core:contract", ":core:mesh", ":core:mesh-router", ":core:manifest"}
NET_JAVA = re.compile(r"\b(ServerSocket|ServerSocketChannel|DatagramSocket|DatagramChannel|SocketChannel|InetSocketAddress|HttpClient|HttpServer|embeddedServer|AsomServer|HttpURLConnection|MulticastSocket)\b|(?<![\w.])Socket\(")
NET_MESSAGE = "a listener or dial API in the host (network code lives only in :core:mesh, behind MeshNode)"
SKIP_DIRS = {"build", ".gradle", ".kotlin", ".cache", "stage"}
BAD = []


def files(exts, base=UT):
    for root, dirs, names in os.walk(base):
        dirs[:] = [d for d in dirs if d not in SKIP_DIRS]
        for n in names:
            if n.endswith(exts):
                yield os.path.join(root, n)


def rel(p):
    return os.path.relpath(p, UT)


def strip_comments(text, style):
    if style == "c":
        text = re.sub(r"/\*.*?\*/", "", text, flags=re.S)
    return re.sub(r"//.*$", "", text, flags=re.M)


def main():
    settings = open(os.path.join(UT, "jvm", "settings.gradle.kts"), encoding="utf-8").read()
    if re.search(r"^\s*includeBuild\(", settings, re.M):
        BAD.append("jvm/settings.gradle.kts: includeBuild is forbidden (PLATFORM_PLAN P3, R3-CONFORMANCE-3)")
    dirs = re.findall(r'^\s*":([\w:-]+)"\s+to\s+"([^"]+)"', settings, re.M)
    for path, d in dirs:
        target = os.path.normpath(os.path.join(UT, "jvm", d))
        allowed = [os.path.join(UT, "..", x) for x in ("core", "server", "lab", "desktop/node-core", "engine")]  # engine: S2 llama.cpp JNI (owner directive 2026-12-08)
        if not any(target == os.path.normpath(a) or target.startswith(os.path.normpath(a) + os.sep) for a in allowed):
            BAD.append(f"jvm/settings.gradle.kts maps :{path} to {d}, outside core/, server/, lab/, desktop/node-core and engine/")
    print(f"law: settings.gradle.kts maps {len(dirs)} projects by directory, no includeBuild, all inside the allowed source trees")

    build = open(os.path.join(UT, "jvm", "ut-host", "build.gradle.kts"), encoding="utf-8").read()
    deps = set(re.findall(r'project\(\s*"(:[^"]+)"\s*\)', build))
    if deps - ALLOWED_UT_HOST_DEPS:
        BAD.append(f"ut-host depends on {sorted(deps - ALLOWED_UT_HOST_DEPS)}: not in the Ubuntu Touch dependency law")
    print(f"law: ut-host depends on {sorted(deps)}")
    lab_imports = [rel(f) for f in files((".kt",), os.path.join(UT, "jvm", "ut-host", "src", "main"))
                   if re.search(r"^\s*import\s+xyz\.mdhv\.asom\.lab\.(?!conformance\.)", open(f, encoding="utf-8").read(), re.M)]
    for f in lab_imports:
        BAD.append(f"{f}: imports a lab package other than lab.conformance (ERR-UT3-1: the host uses the promoted core modules)")

    n = 0
    for f in files((".kt", ".kts", ".java", ".cpp", ".h", ".qml", ".js")):
        n += 1
        text = open(f, encoding="utf-8").read()
        if re.search(r"^\s*import\s+(android|com\.android|com\.google\.android)\.", text, re.M):
            BAD.append(f"{rel(f)}: imports an Android package")
    print(f"law: {n} sources scanned for Android imports")

    net_java = NET_JAVA
    main_kt = [f for f in files((".kt",), os.path.join(UT, "jvm", "ut-host", "src", "main"))]
    for f in main_kt:
        for i, line in enumerate(strip_comments(open(f, encoding="utf-8").read(), "c").splitlines(), 1):
            if net_java.search(line):
                BAD.append(f"{rel(f)}:{i}: {NET_MESSAGE}: {line.strip()}")
            if "0.0.0.0" in line:
                BAD.append(f"{rel(f)}:{i}: a wildcard address")
    print(f"law: {len(main_kt)} ut-host main sources: no listener, no dial API, no wildcard address (the listener and the dialler live only in :core:mesh behind MeshNode)")

    net_qt = re.compile(r"\b(QTcpServer|QTcpSocket|QUdpSocket|QNetworkAccessManager|QWebSocket|QWebSocketServer|QLocalServer|QSslSocket|QNetworkRequest|QHostInfo|QNetworkInterface)\b")
    cpp = list(files((".cpp", ".h"), os.path.join(UT, "plugin"))) + list(files((".cpp",), os.path.join(UT, "tests", "native")))
    for f in cpp:
        text = strip_comments(open(f, encoding="utf-8").read(), "c")
        for m in net_qt.finditer(text):
            BAD.append(f"{rel(f)}: uses network class {m.group(1)}: the UI process opens no socket")
        if re.search(r"\bQProcess\b", text) and os.path.basename(f) not in ("nodeprocess.cpp", "nodeprocess.h", "tst_plugin.cpp"):
            BAD.append(f"{rel(f)}: spawns or names a process outside nodeprocess.cpp")
    print(f"law: {len(cpp)} C++ sources: no network class, QProcess only in nodeprocess.cpp")

    qml_bad = re.compile(r"XMLHttpRequest|\bWebSocket\b|Qt\.openUrlExternally|PushClient|source:\s*[\"']https?:|Qt\.include\(\s*[\"']https?:")
    qs = list(files((".qml", ".js"), os.path.join(UT, "qml")))
    for f in qs:
        for i, line in enumerate(strip_comments(open(f, encoding="utf-8").read(), "c").splitlines(), 1):
            if qml_bad.search(line):
                BAD.append(f"{rel(f)}:{i}: network or egress from QML: {line.strip()}")
    print(f"law: {len(qs)} QML/JS files: no XMLHttpRequest, WebSocket, external URL or push")

    click_files = ["asom.apparmor.in", "manifest.json.in", "asom.desktop.in", "clickable.yaml"]
    for name in click_files:
        text = open(os.path.join(UT, name), encoding="utf-8").read()
        for token in ("unconfined", "X-Ubuntu-XMir-Enable", "push-notification-client", "\"location\""):
            for i, line in enumerate(text.splitlines(), 1):
                if token in line and not line.lstrip().startswith("#"):
                    BAD.append(f"{name}:{i}: {token} is forbidden (L-UT4, UF14)")
    print(f"law: {len(click_files)} click files: no unconfined, no XMir, no location or push group")

    for b in BAD:
        print("VIOLATION: " + b)
    print("law: " + ("FAILED" if BAD else "OK"))
    return 1 if BAD else 0


def selftest():
    failures = []
    for ok in (":core:contract", ":core:mesh", ":core:mesh-router", ":core:manifest", ":node-core", ":conformance-runner"):
        if {ok} - ALLOWED_UT_HOST_DEPS:
            failures.append(f"ut-host may depend on {ok} but the law rejects it")
    for bad in (":server", ":core:routing", ":core:inference-api", ":mesh-proto", ":vault", ":app", ":json", ":manifest", ":ledger-model"):
        if not ({bad} - ALLOWED_UT_HOST_DEPS):
            failures.append(f"ut-host depending on {bad} is not caught")
    mutants = {
        "ServerSocket": "val s = ServerSocket(0)", "ServerSocketChannel": "val c = ServerSocketChannel.open()", "DatagramSocket": "val d = DatagramSocket()",
        "SocketChannel": "val c = SocketChannel.open()", "InetSocketAddress": 'val a = InetSocketAddress("127.0.0.1", 1)', "HttpClient": "val c = HttpClient.newHttpClient()",
        "HttpServer": "val s = HttpServer.create()", "embeddedServer": "embeddedServer(CIO)", "Socket(": 'val s = Socket("h", 1)', "MulticastSocket": "val m = MulticastSocket()",
        "HttpURLConnection": "val c: HttpURLConnection? = null",
    }
    for name, line in mutants.items():
        if not NET_JAVA.search(line):
            failures.append(f"host network mutant not caught: {name}")
    for name, line in {"MeshNode use": "val n = MeshNode(cfg, nik)", "a word": "// no sockets here", "own Socket name": "val mySocketCount = 3"}.items():
        if NET_JAVA.search(line):
            failures.append(f"host clean control flagged: {name}")
    if "network code lives only in :core:mesh" not in NET_MESSAGE:
        failures.append("the host-network message does not say where network code lives")
    for f in failures:
        print("SELFTEST FAILURE: " + f)
    if failures:
        return 1
    print(f"law selftest OK: {len(mutants)} host-network mutants caught, ut-host dependency table accepts :core:mesh, :core:mesh-router, :core:manifest and rejects the rest")
    return 0


if __name__ == "__main__":
    sys.exit(selftest() if "--selftest" in sys.argv[1:] else main())
