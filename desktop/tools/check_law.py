#!/usr/bin/env python3
"""Static checks of the desktop build (PLATFORM_PLAN section 0 and 2; linux.md 3.4). Standard library only.

  * desktop/settings.gradle.kts maps exactly the eight pure-JVM root projects by directory (the five of S1/S2 and, since S3,
    :core:manifest, :core:mesh and :core:mesh-router), never uses includeBuild, and keeps the two marked track lines for the
    Windows and macOS tracks;
  * :node-core depends on the mapped root projects only (S3: it may use :core:mesh, :core:mesh-router and :core:manifest);
    :node on :node-core only; :loadgen on :node-core, :core:mesh-router and :core:contract only (no lab, no Android module);
  * no `android.` / `com.android` / `com.google.android` import anywhere under desktop/;
  * no wildcard bind address; no listener API (the ServerSocket and Datagram families, MulticastSocket, embeddedServer,
    AsomServer, com.sun.net.httpserver) in any main source EXCEPT the single AF_UNIX control server (ControlServer.kt,
    ERR-DL2-3), which must open StandardProtocolFamily.UNIX and name no Internet socket API; tests may bind loopback;
  * no outbound network API (HTTP client, URL connection, TCP Socket, Internet-address SocketChannel) in ANY main source:
    the node dials only through the ledger-writing egress layer of :core:mesh (invariant 3);
  * the :loadgen sources name no socket API at all (it reaches the node through :node-core's control client);
  * no bare print/println and no System.out/System.err in a main source except the ONE injected-stream file of a launcher:
    NodeEnv.kt in :node-core and LoadgenEnv.kt in :loadgen (T17(c), H3);
  * S3 (Amendment 3): `Egress.PEER` is ALLOWED here (the enum grew under the amendment; the frozen-member guarantee moved to
    :core:contract's EgressMemberSetTest). What stays banned is DECLARING anything named Egress, or an Egress member, outside
    core: no `enum class Egress`, `class Egress`, `object Egress`, `interface Egress`, `typealias Egress`, and no extension
    `val Egress.x` / `fun Egress.x` that would add one;
  * every fixture host directory carries a SYNTHETIC.txt label.
Prints one line per check and exits non-zero on a violation. `--selftest` plants one mutant per forbidden API and rule and requires
every one to be caught, and requires the LISTENER, WILDCARD and DIAL patterns to equal those of lab/tools/check_law.py (every shared
pattern is compared; the lab's frozen-enum rule is the one that is NOT, because the two builds now differ on it on purpose).
"""
import ast
import os
import re
import sys

DESKTOP = os.path.normpath(os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
CONTROL_SERVER = "ControlServer.kt"

LISTENER = (
    r"ServerSocket|DatagramSocket|DatagramChannel|MulticastSocket|embeddedServer|AsomServer\(|HttpsServer|HttpServer"
    r"|com\.sun\.net\.httpserver"
)
WILDCARD = r"(InetSocketAddress|getByName|getAllByName|bind)\(\s*\"(::|0:0:0:0:0:0:0:0)\"|InetSocketAddress\(\s*[\w.]+\s*\)"
DIAL = (
    r"HttpClient|HttpURLConnection|HttpsURLConnection|openConnection\(|\.openStream\(|\bSocket\(|SSLSocket|\bURL\("
    r"|SocketChannel\.open\([^)]*Inet|connect\(\s*(java\.net\.)?InetSocketAddress"
)
LISTENER_RE = re.compile(LISTENER)
WILDCARD_RE = re.compile(WILDCARD)
DIAL_RE = re.compile(DIAL)
# The patterns the two builds must share. The lab's PEER_ENUM rule is deliberately NOT among them (S3, Amendment 3).
SHARED_PATTERNS = ("LISTENER", "WILDCARD", "DIAL")

# S3: declaring a type named Egress, or adding a member to it from outside, is banned outside core. Using Egress.PEER is not.
EGRESS_DECL = r"\b(?:enum\s+class|class|object|interface|typealias)\s+Egress\b|\b(?:val|var|fun)\s+Egress\s*\.\s*\w"
EGRESS_DECL_RE = re.compile(EGRESS_DECL)

# The loadgen reaches the node through :node-core's control client, so no socket API of any kind may appear in its sources.
LOADGEN_SOCKET = r"SocketChannel|UnixDomainSocketAddress|\bSocket\b|StandardProtocolFamily|InetSocketAddress|InetAddress|DatagramChannel"
LOADGEN_SOCKET_RE = re.compile(LOADGEN_SOCKET)

MAPPED = {
    ":core", ":core:contract", ":core:catalogue", ":core:routing", ":core:inference-api", ":server", ":engine", ":engine:jni",
    # S3 (s3-mesh-router): :server now depends on :core:mesh-router, which depends on these two
    ":core:manifest", ":core:mesh", ":core:mesh-router",
}
ALLOWED_DEPS = {
    # :engine:jni (S2): the in-process llama.cpp engine the desktop node serves through (owner directive 2026-12-08, OD-14)
    # S3: :core:mesh, :core:mesh-router and :core:manifest (the node's mesh, router and manifest)
    "node-core": {
        ":core:contract", ":core:catalogue", ":core:routing", ":core:inference-api", ":server", ":engine:jni",
        ":core:mesh", ":core:mesh-router", ":core:manifest",
    },
    "node": {":node-core"},
    # S3: the load generator (batch mode of the MeshScheduler); the module itself is s3-desktop's, the row is pre-added here
    "loadgen": {":node-core", ":core:mesh-router", ":core:contract"},
}
# The ONE file per launcher that may hold the injected streams (and so the only bare print of that launcher).
PRINT_FILE = {"node-core": "NodeEnv.kt", "loadgen": "LoadgenEnv.kt"}


def module_of(rel):
    return rel.replace(os.sep, "/").split("/", 1)[0]


def net_violations(rel, name, text):
    """The network rules for one MAIN source: no wildcard address, no listener but the AF_UNIX control server, no dial, no socket API in loadgen."""
    found = []
    if "0.0.0.0" in text or re.search(r'"::"', text):
        found.append(f"{rel}: names a wildcard address")
    if name == CONTROL_SERVER:
        # ERR-DL2-3: the one allowed listener, AF_UNIX only.
        if not re.search(r"ServerSocketChannel\.open\(StandardProtocolFamily\.UNIX\)", text) or re.search(
            r"InetSocketAddress|InetAddress|StandardProtocolFamily\.INET|ServerSocket\(|DatagramSocket|DatagramChannel|localhost|127\.0\.0\.1", text
        ):
            found.append(f"{rel}: the control server must open an AF_UNIX listener and name no Internet socket API")
    elif LISTENER_RE.search(text):
        found.append(f"{rel}: creates a listener in a main source (only the AF_UNIX control server may): {LISTENER_RE.search(text).group(0)}")
    if WILDCARD_RE.search(text):
        found.append(f"{rel}: names a wildcard bind address: {WILDCARD_RE.search(text).group(0)}")
    if DIAL_RE.search(text):
        found.append(f"{rel}: uses an outbound network API in a main source: {DIAL_RE.search(text).group(0)}")
    if module_of(rel) == "loadgen" and LOADGEN_SOCKET_RE.search(text):
        found.append(f"{rel}: names a socket API in :loadgen (it must use :node-core's control client): {LOADGEN_SOCKET_RE.search(text).group(0)}")
    return found


def print_violations(rel, name, text):
    """The bare-print rule for one MAIN source: only the launcher's single injected-stream file may print."""
    if not (re.search(r"(?<![\w.])(?<!fun )(println|print)\(", text) or re.search(r"System\.(out|err)", text)):
        return []
    if PRINT_FILE.get(module_of(rel)) == name:
        return []
    return [f"{rel}: prints outside the injected streams (T17(c))"]


def egress_violations(rel, text):
    """S3: declaring a type or a member named Egress outside core is banned (using Egress.PEER is not)."""
    m = EGRESS_DECL_RE.search(text)
    return [f"{rel}: declares an Egress type or member outside core: {m.group(0)}"] if m else []


def dep_violations(mod, text):
    allowed = ALLOWED_DEPS[mod]
    deps = set(re.findall(r'project\(\s*"(:[^"]+)"\s*\)', text))
    extra = deps - allowed
    return [f"{mod}: depends on {sorted(extra)}, which the desktop dependency law does not allow"] if extra else []


def lab_pattern(lab_text, name):
    m = re.search(r"^" + name + r" = (\((?:\n[^\n]*)*?\n\)|r\"[^\n]*\")\n", lab_text, re.M)
    if not m:
        return None
    return ast.literal_eval(m.group(1))


def pattern_mismatches(lab_text):
    """Every shared pattern, compared with the lab's. The lab's PEER rule is not a shared pattern and is never compared."""
    own = {"LISTENER": LISTENER, "WILDCARD": WILDCARD, "DIAL": DIAL}
    out = []
    for name in SHARED_PATTERNS:
        other = lab_pattern(lab_text, name)
        if other is None:
            out.append(f"could not read {name} from lab/tools/check_law.py")
        elif other != own[name]:
            out.append(f"{name} differs from lab/tools/check_law.py: the two builds must share one pattern family")
    return out


def selftest():
    mutants = {
        "HttpServer": 'val s = HttpServer.create(InetSocketAddress("127.0.0.1", 8080), 0)',
        "AsynchronousServerSocketChannel": "val c = AsynchronousServerSocketChannel.open()",
        "DatagramChannel": "val c = DatagramChannel.open()",
        "DatagramSocket": "val c = DatagramSocket(5353)",
        "MulticastSocket": "val c = MulticastSocket(5353)",
        "ServerSocketChannel inet": "val c = ServerSocketChannel.open()",
        "wildcard ::": 'val a = InetSocketAddress("::", 5353)',
        "wildcard port-only": "val a = InetSocketAddress(9090)",
        "wildcard 0.0.0.0": 'val a = "0.0.0.0"',
        "HttpClient": "val c = java.net.http.HttpClient.newHttpClient()",
        "HttpURLConnection": 'val c = java.net.URL("https://example.invalid").openConnection()',
        "URL stream": 'val s = URL("https://example.invalid").openStream()',
        "Socket": 'val s = java.net.Socket("example.invalid", 443)',
        "SSLSocket": "val s: SSLSocket? = null",
        "SocketChannel inet": 'val c = SocketChannel.open(InetSocketAddress("example.invalid", 443))',
        "SocketChannel connect": 'c.connect(InetSocketAddress("example.invalid", 443))',
    }
    clean = {
        "unix SocketChannel": "val c = SocketChannel.open(UnixDomainSocketAddress.of(path))",
        "plain code": "fun add(a: Int, b: Int) = a + b",
        "two-arg loopback address": 'val a = InetSocketAddress("127.0.0.1", 0)',
    }
    failures = []
    for name, line in mutants.items():
        if not net_violations("node/src/main/kotlin/Mutant.kt", "Mutant.kt", line + "\n"):
            failures.append(f"mutant not caught: {name}")
    for name, line in clean.items():
        if net_violations("node/src/main/kotlin/Clean.kt", "Clean.kt", line + "\n"):
            failures.append(f"clean control flagged: {name}")
    control_ok = "val s = ServerSocketChannel.open(StandardProtocolFamily.UNIX)\n"
    if net_violations("node/src/main/kotlin/ControlServer.kt", CONTROL_SERVER, control_ok):
        failures.append("the AF_UNIX control server pattern is flagged")
    if not net_violations("node/src/main/kotlin/ControlServer.kt", CONTROL_SERVER, control_ok + mutants["HttpClient"] + "\n"):
        failures.append("a dial inside the control server is not caught")

    # (b) S3: Egress.PEER is allowed; declaring Egress or one of its members outside core is not.
    peer_use = "val e = Egress." + "PEER\nwhen (e) { Egress.LOCAL -> 1; Egress.CLOUD -> 2 }\nimport xyz.mdhv.asom.contract.Egress\n"
    if egress_violations("node-core/src/main/kotlin/Uses.kt", peer_use):
        failures.append("using Egress.PEER is flagged: the rule must allow it (Amendment 3)")
    egress_mutants = {
        "enum class Egress": 'enum class Egress { LOCAL, CLOUD }',
        "enum class Egress with members": 'enum class Egress(val wire: String) { LOCAL("local"), PEER("peer"), LAN("lan") }',
        "class Egress": "class Egress(val x: Int)",
        "object Egress": "object Egress { val PEER = 1 }",
        "interface Egress": "interface Egress",
        "typealias Egress": "typealias Egress = String",
        "extension val": 'val Egress.MESH get() = "mesh"',
        "extension fun": "fun Egress.relay() = 1",
    }
    for name, line in egress_mutants.items():
        if not egress_violations("node-core/src/main/kotlin/Mutant.kt", line + "\n"):
            failures.append(f"Egress declaration mutant not caught: {name}")
    for name, line in {"EgressRow type": "class EgressRow(val e: Egress)", "a word": "// the Egress column", "a use": "val v = Egress.valueOf(\"x\")"}.items():
        if egress_violations("node-core/src/main/kotlin/Clean.kt", line + "\n"):
            failures.append(f"Egress clean control flagged: {name}")

    # (c) the dependency table: the loadgen row, and the S3 additions of node-core
    if dep_violations("loadgen", 'dependencies { api(project(":node-core")); api(project(":core:mesh-router")); api(project(":core:contract")) }'):
        failures.append("the loadgen row rejects its own allowed dependencies")
    for bad in (":server", ":core:routing", ":core:mesh", ":engine:jni", ":lab", ":app"):
        if not dep_violations("loadgen", f'dependencies {{ api(project("{bad}")) }}'):
            failures.append(f"loadgen depending on {bad} is not caught")
    for ok in (":core:mesh", ":core:mesh-router", ":core:manifest"):
        if dep_violations("node-core", f'dependencies {{ api(project("{ok}")) }}'):
            failures.append(f"node-core may depend on {ok} (S3) but the table rejects it")
    for bad in (":vault", ":mesh-proto", ":lab"):
        if not dep_violations("node-core", f'dependencies {{ api(project("{bad}")) }}'):
            failures.append(f"node-core depending on {bad} is not caught")
    if not dep_violations("node", 'dependencies { api(project(":core:mesh-router")) }'):
        failures.append("node depending on :core:mesh-router is not caught (the launcher takes :node-core only)")

    # (d) the print rule: exactly one injected-stream file per launcher
    bare = 'fun f() { println("x") }\n'
    cases = [
        ("node-core/src/main/kotlin/NodeEnv.kt", "NodeEnv.kt", True), ("loadgen/src/main/kotlin/LoadgenEnv.kt", "LoadgenEnv.kt", True),
        ("node-core/src/main/kotlin/Other.kt", "Other.kt", False), ("loadgen/src/main/kotlin/Other.kt", "Other.kt", False),
        ("loadgen/src/main/kotlin/NodeEnv.kt", "NodeEnv.kt", False), ("node-core/src/main/kotlin/LoadgenEnv.kt", "LoadgenEnv.kt", False),
        ("node/src/main/kotlin/NodeEnv.kt", "NodeEnv.kt", False), ("node/src/main/kotlin/Main.kt", "Main.kt", False),
    ]
    for rel, name, allowed in cases:
        got = not print_violations(rel, name, bare)
        if got != allowed:
            failures.append(f"print rule: {rel} should be {'allowed' if allowed else 'rejected'}")
    if not print_violations("loadgen/src/main/kotlin/Other.kt", "Other.kt", "val o = System.out\n"):
        failures.append("print rule: System.out in a loadgen file is not caught")
    if print_violations("loadgen/src/main/kotlin/Other.kt", "Other.kt", "fun println(x: Int) = x\nval s = \"a\"\n"):
        failures.append("print rule: a declaration named println is flagged")

    # (e) the net rule treats loadgen like node, and stricter: no socket API at all
    for name, line in mutants.items():
        if not net_violations("loadgen/src/main/kotlin/Mutant.kt", "Mutant.kt", line + "\n"):
            failures.append(f"loadgen mutant not caught: {name}")
    if not net_violations("loadgen/src/main/kotlin/Client.kt", "Client.kt", "val c = SocketChannel.open(UnixDomainSocketAddress.of(path))\n"):
        failures.append("an AF_UNIX socket in loadgen is not caught (it must use node-core's control client)")
    if net_violations("loadgen/src/main/kotlin/Clean.kt", "Clean.kt", "val c = ControlClient.connect(path)\nfun add(a: Int, b: Int) = a + b\n"):
        failures.append("loadgen using node-core's control client is flagged")
    if net_violations("node-core/src/main/kotlin/Client.kt", "Client.kt", "val c = SocketChannel.open(UnixDomainSocketAddress.of(path))\n"):
        failures.append("node-core's own AF_UNIX control client is flagged")

    # the shared patterns equal the lab's; the comparison itself is proved by mutants
    lab = os.path.join(DESKTOP, "..", "lab", "tools", "check_law.py")
    lab_text = open(lab, encoding="utf-8").read() if os.path.isfile(lab) else ""
    failures.extend(pattern_mismatches(lab_text))
    for name, needle in (("LISTENER", "ServerSocket|"), ("DIAL", "HttpClient|"), ("WILDCARD", "getByName")):
        mutated = lab_text.replace(needle, needle + "X", 1)
        if mutated == lab_text or not any(name in m for m in pattern_mismatches(mutated)):
            failures.append(f"a changed {name} in the lab file is not detected: the pattern comparison is not live")
    if any("PEER" in m for m in pattern_mismatches(lab_text.replace("PEER_ENUM", "PEER_ENUM_RENAMED"))):
        failures.append("the lab's PEER rule must not be part of the pattern comparison")
    if pattern_mismatches(lab_text.replace('PEER_ENUM = "Egress" + "." + "PEER"', 'PEER_ENUM = "something else"')):
        failures.append("changing the lab's PEER rule must not change the comparison")
    if not pattern_mismatches(""):
        failures.append("an unreadable lab file is not reported")

    for f in failures:
        print("SELFTEST FAILURE: " + f)
    if failures:
        return 1
    n_mut = len(mutants) + len(egress_mutants) + 1
    print(f"law selftest OK: {n_mut} mutants caught, {len(clean)} clean controls passed, Egress.PEER allowed, loadgen row and print/net rules proved, shared patterns equal lab/tools/check_law.py")
    return 0


def files(exts):
    for base, dirs, names in os.walk(DESKTOP):
        dirs[:] = [d for d in dirs if d not in ("build", ".gradle", ".kotlin")]
        for n in names:
            if n.endswith(exts):
                yield os.path.join(base, n)


def is_test(rel):
    return "/src/test/" in rel.replace(os.sep, "/")


def main(argv):
    if "--selftest" in argv:
        return selftest()
    bad = []
    settings = open(os.path.join(DESKTOP, "settings.gradle.kts"), encoding="utf-8").read()
    if re.search(r"^\s*includeBuild\(", settings, re.M):
        bad.append("settings.gradle.kts: includeBuild is forbidden (PLATFORM_PLAN P3, R3-CONFORMANCE-3)")
    mapped = set(re.findall(r'^\s*":([\w:-]+)"\s+to\s+"\.\./', settings, re.M))
    mapped = {":" + m for m in mapped}
    if mapped != MAPPED:
        bad.append(f"settings.gradle.kts maps {sorted(mapped)}, expected exactly {sorted(MAPPED)}")
    for marker in ("WINDOWS TRACK adds exactly one line", "MACOS TRACK adds exactly one line"):
        if marker not in settings:
            bad.append(f"settings.gradle.kts lost the marker comment '{marker}'")
    print("law: settings.gradle.kts maps the pure-JVM root projects (S3: with :core:manifest, :core:mesh, :core:mesh-router) by directory, no includeBuild, track markers present")

    checked = 0
    for mod in ALLOWED_DEPS:
        path = os.path.join(DESKTOP, mod, "build.gradle.kts")
        if not os.path.isfile(path):
            print(f"law: module {mod} has no build file yet (its row is pre-added)")
            continue
        checked += 1
        bad.extend(dep_violations(mod, open(path, encoding="utf-8").read()))
    print(f"law: {checked} module build files checked against the desktop dependency table ({len(ALLOWED_DEPS)} rows)")

    n = 0
    control_servers = []
    print_files = {m: [] for m in PRINT_FILE}
    for f in files((".kt", ".kts", ".java")):
        n += 1
        text = open(f, encoding="utf-8").read()
        rel = os.path.relpath(f, DESKTOP)
        main_src = "/src/main/" in rel.replace(os.sep, "/")
        if re.search(r"^\s*import\s+(android|com\.android|com\.google\.android)\.", text, re.M):
            bad.append(f"{rel}: imports an Android package")
        bad.extend(egress_violations(rel, text))
        if main_src:
            bad.extend(net_violations(rel, os.path.basename(f), text))
            if os.path.basename(f) == CONTROL_SERVER:
                control_servers.append(rel)
            bad.extend(print_violations(rel, os.path.basename(f), text))
            if PRINT_FILE.get(module_of(rel)) == os.path.basename(f):
                print_files[module_of(rel)].append(rel)
    print(f"law: {n} Kotlin/Java sources scanned (no android imports, no Egress declaration outside core, no wildcard bind, no listener but the AF_UNIX control server, no bare print outside the one injected-stream file per launcher)")
    if len(control_servers) > 1:
        bad.append(f"more than one control server source: {control_servers}")
    for mod, found in print_files.items():
        if len(found) > 1:
            bad.append(f"more than one injected-stream file in {mod}: {found}")

    fx = os.path.join(DESKTOP, "node", "src", "test", "resources", "fixtures", "sysfs")
    hosts = sorted(os.listdir(fx)) if os.path.isdir(fx) else []
    for h in hosts:
        label = os.path.join(fx, h, "SYNTHETIC.txt")
        if not os.path.isfile(label) or not open(label, encoding="utf-8").read().startswith("SYNTHETIC FIXTURE"):
            bad.append(f"fixture host {h}: missing or wrong SYNTHETIC.txt label")
    if hosts != ["ci-vm", "deck-lcd", "deck-oled", "dell"]:
        bad.append(f"fixture hosts are {hosts}, expected ci-vm, dell, deck-lcd, deck-oled")
    print(f"law: {len(hosts)} fixture hosts, each labelled SYNTHETIC")

    if bad:
        for b in bad:
            print("VIOLATION: " + b)
        return 1
    print("law: OK")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
