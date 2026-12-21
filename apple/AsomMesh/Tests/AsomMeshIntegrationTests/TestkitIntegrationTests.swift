// macOS integration (CI-ONLY, evidence level E5: "two stacks, one runner, CI hosted VM"): this Swift requester over Network.framework against the JVM testkit
// lender (core/mesh TestLenderMain) on the same runner. NOT DEVICE EVIDENCE, and it has never run in the session that wrote it (no macOS here).
//
// Mode (recorded in the evidence file): ALWAYS 'testkit loopback, test-only' on macOS. The JVM testkit's interface provider classifies every non-Linux interface OTHER
// (MESH_CORE.md, JvmInterfaceProvider), so a testkit lender on macOS can neither confirm nor bind en0's RFC1918 address and can only listen in its test-only
// loopback mode. This test does NOT start a lender without --loopback and does NOT use the production AddressPolicy: it always passes --loopback and the Swift side
// uses the @testable loopback policy. It only probes en0 and writes what it found (and that loopback was used) to $ASOM_IT_REPORT. A connection to 127.0.0.1 runs over
// lo0, which NetworkPeerDialer maps to the LAN path only for a policy that allows loopback (the test factory), so production dialling is unchanged.
//
// Once ASOM_TESTKIT_DIR is set this is the E5 evidence, so a lender that cannot start FAILS the test; it is never skipped.
//
// Needs: ASOM_TESTKIT_DIR (the unzipped mesh-testkit-UNSIGNED-not-for-release.zip), `java` on PATH, an unlocked default keychain (the workflow makes one).
#if canImport(Network) && canImport(Security) && canImport(CryptoKit)
import AsomMeshClient
import AsomMeshIdentity
import AsomMeshTransport
import CryptoKit
import Foundation
import Network
import Security
import XCTest
@testable import AsomMeshCore

/// A JVM node as a child process: its stdout is read line by line, its stdin is open for typed codes.
final class JvmNode: @unchecked Sendable {
    let process = Process()
    private let out = Pipe(), inp = Pipe()
    private let lock = NSLock()
    private var lines: [String] = []
    let dir: String

    init(testkit: String, args: [String]) throws {
        dir = NSTemporaryDirectory() + "asom-it-\(UUID().uuidString)"
        try FileManager.default.createDirectory(atPath: dir, withIntermediateDirectories: true)
        process.executableURL = URL(fileURLWithPath: testkit + "/bin/test-lender.sh")
        process.arguments = args + ["--dir", dir]
        process.standardOutput = out
        process.standardInput = inp
        // The lender's stderr (uncaught exceptions, JVM warnings) is evidence for a failed ceremony: keep it in the node's own directory, never discard it.
        FileManager.default.createFile(atPath: dir + "/stderr.txt", contents: nil)
        process.standardError = FileHandle(forWritingAtPath: dir + "/stderr.txt") ?? FileHandle.nullDevice
        out.fileHandleForReading.readabilityHandler = { [weak self] h in
            let d = h.availableData
            guard !d.isEmpty, let s = String(data: d, encoding: .utf8) else { return }
            self?.lock.withLock { self?.lines += s.split(separator: "\n").map(String.init) }
        }
        try process.run()
    }

    func waitFor(prefix: String, seconds: Double = 60) -> String? {
        let end = Date().addingTimeInterval(seconds)
        while Date() < end {
            if let l = lock.withLock({ lines.first { $0.hasPrefix(prefix) } }) { return l }
            Thread.sleep(forTimeInterval: 0.05)
        }
        return nil
    }

    var all: [String] { lock.withLock { lines } }

    /// What the JVM side saw, for a failure message: its stdout (REFUSAL / PAIRSTATE / PAIRING lines), its stderr, and the head of its ledger and frame tap.
    func diagnostics() -> String {
        func head(_ path: String, _ n: Int, _ width: Int) -> String {
            guard let d = FileManager.default.contents(atPath: path) else { return "(absent)" }
            return String(decoding: d, as: UTF8.self).split(separator: "\n").prefix(n).map { String($0.prefix(width)) }.joined(separator: "\n    ")
        }
        return "lender alive=\(process.isRunning)\n  lender stdout: " + all.joined(separator: " | ") + "\n  lender stderr: " + head(dir + "/stderr.txt", 20, 300)
            + "\n  lender ledger:\n    " + head(dir + "/ledger.jsonl", 24, 260) + "\n  lender frames:\n    " + head(dir + "/frames.jsonl", 16, 200)
    }
    func send(_ line: String) { inp.fileHandleForWriting.write(Data((line + "\n").utf8)) }
    func kill() { if process.isRunning { process.terminate() } }
    deinit { kill() }

    /// The lender's own ledger rows, read back strictly.
    func ledger() -> [JValue] {
        guard let d = FileManager.default.contents(atPath: dir + "/ledger.jsonl") else { return [] }
        return String(decoding: d, as: UTF8.self).split(separator: "\n").compactMap { if case let .success(v) = StrictJSON.parse(Array($0.utf8)) { return v } else { return nil } }
    }
}

/// A software NIK for the test process (the Secure Enclave is not on a CI VM).
struct ITNik: NikSigner {
    let key = P256.Signing.PrivateKey()
    let keyTier = KeyTier.osKeystore
    var spki: [UInt8] { SpkiP256.encode(key.publicKey) }
    func signRaw(_ message: [UInt8]) throws -> [UInt8] { Array(try key.signature(for: Data(message)).rawRepresentation) }
}

/// A pairing call that failed, with everything both sides can say about why: the Swift error, why the Network.framework connection ended, and what the JVM lender logged.
struct ITPairFailure: Error, CustomStringConvertible {
    let error: String
    let swiftClose: [String]
    let lender: String
    var description: String { "pairing failed: \(error)\n  swift connection events: \(swiftClose.isEmpty ? "(none)" : swiftClose.joined(separator: " | "))\n  \(lender)" }
}

final class ITCloseLog: @unchecked Sendable {
    private let lock = NSLock()
    private var lines: [String] = []
    func add(_ s: String) { lock.withLock { lines.append(s) } }
    var all: [String] { lock.withLock { lines } }
}

/// The testkit lender printed no QR line within the wait. A failure, never a skip: the integration evidence would otherwise be vacuous.
struct LenderStartFailure: Error, CustomStringConvertible {
    let output: String
    var description: String { "the testkit lender did not start (no QR line): \(output)" }
}

final class TestkitIntegrationTests: XCTestCase {
    private var testkit: String!
    private var report: String?
    private var loopbackPolicy: AddressPolicy!
    private var mode = "testkit loopback, test-only"
    private let closeLog = ITCloseLog()

    /// `client.pair`, with the evidence of both sides attached to a failure (the bare `pairingFailed(connectionLost)` says only that the connection ended).
    private func pairDiagnosed(_ client: MeshClient, _ qr: String, _ lender: JvmNode) async throws -> PairingTicket {
        do { return try await client.pair(uri: qr) } catch {
            try? await Task.sleep(nanoseconds: 300_000_000)  // let the JVM's refusal line and the last Network.framework event land
            throw ITPairFailure(error: "\(error)", swiftClose: closeLog.all, lender: lender.diagnostics())
        }
    }

    override func setUpWithError() throws {
        guard let t = ProcessInfo.processInfo.environment["ASOM_TESTKIT_DIR"], !t.isEmpty else { throw XCTSkip("ASOM_TESTKIT_DIR is not set: the JVM testkit is only unpacked on the CI runner") }
        testkit = t
        report = ProcessInfo.processInfo.environment["ASOM_IT_REPORT"]
        loopbackPolicy = AddressPolicy.meshPlusLoopbackForTests()  // @testable: test-only
    }

    private func note(_ s: String) {
        print("IT | \(s)")
        if let r = report, let h = FileHandle(forWritingAtPath: r) ?? { FileManager.default.createFile(atPath: r, contents: nil); return FileHandle(forWritingAtPath: r) }() {
            h.seekToEndOfFile()
            h.write(Data((s + "\n").utf8))
            h.closeFile()
        }
    }

    /// en0's IPv4 address, if any.
    private func en0() -> String? {
        var ifap: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&ifap) == 0 else { return nil }
        defer { freeifaddrs(ifap) }
        var p = ifap
        while let i = p {
            if String(cString: i.pointee.ifa_name) == "en0", let a = i.pointee.ifa_addr, a.pointee.sa_family == sa_family_t(AF_INET) {
                var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
                getnameinfo(a, socklen_t(a.pointee.sa_len), &host, socklen_t(host.count), nil, 0, NI_NUMERICHOST)
                return String(cString: host)
            }
            p = i.pointee.ifa_next
        }
        return nil
    }

    private func newClient(foreground: @escaping @Sendable () -> Bool = { true }, order: ProviderOrder = ProviderOrder()) throws -> (MeshClient, PeerRegistry, String, ITNik) {
        let dir = NSTemporaryDirectory() + "asom-it-client-\(UUID().uuidString)"
        try FileManager.default.createDirectory(atPath: dir, withIntermediateDirectories: true)
        let nik = ITNik()
        let leaf = AppleLeaf(nik: nik, service: "xyz.mdhv.asom.mesh.it.\(UUID().uuidString)")
        let registry = PeerRegistry(FileRegistryStore(path: dir + "/peers.json"))
        let clock: @Sendable () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1000) }
        let ledger = NodeLedger(nodeTag: nik.pin.nodeTag, sink: try JsonlSink(path: dir + "/mesh-ledger.jsonl"), clock: clock)
        let nw = NetworkPeerDialer(registry: registry, leaf: { try leaf.current(nowEpochSec: $0) }, clock: clock)
        let log = closeLog
        nw.closeDiagnostics = { log.add($0) }
        let dialer = RecordingDialer(nw, leaf: leaf, clock: clock, note: { [self] in note($0) })
        let me = RequesterIdentity(nodeId: nik.pin.nodeId, name: "CI Mac (requester)", platform: .macos, keyTier: nik.keyTier, sw: "asom-apple/0.1.0")
        let client = MeshClient(config: .init(identity: me, appPairingId: "it", localAliasKey: AppleSecrets.randomBytes(32)), registry: registry, endpoints: EndpointBook(path: dir + "/endpoints.json", policy: loopbackPolicy),
                                node: ledger, dialer: dialer, order: order, foreground: foreground, clock: clock, random: { AppleSecrets.randomBytes($0) }, policy: loopbackPolicy)
        return (client, registry, dir, nik)
    }

    private func startLender(_ extra: [String] = [], port: Int) throws -> (JvmNode, String) {
        // probe (recorded only): the lender is ALWAYS started with --loopback below, because the testkit cannot bind en0 on macOS (non-Linux interfaces are OTHER)
        if let ip = en0() {
            let rfc = Endpoints.parse("\(ip):1").map { Endpoints.eligible($0, policy: .mesh) } ?? false
            note("probe | en0=\(ip) rfc1918_or_private=\(rfc) | testkit JvmInterfaceProvider is Linux-only, so the lender cannot bind it; using test-only loopback")
        } else {
            note("probe | en0 has no IPv4 address | using test-only loopback")
        }
        let n = try JvmNode(testkit: testkit, args: ["--role", "lender", "--loopback", "--port", String(port), "--sas-stdin", "--decode-tps", "200", "--ttft-ms", "30"] + extra)
        guard let qr = n.waitFor(prefix: "QR: ") else { n.kill(); throw LenderStartFailure(output: n.all.joined(separator: " | ")) }
        return (n, String(qr.dropFirst(4)))
    }

    private func digits(_ sas: String) -> String { sas.filter { $0.isNumber } }

    func testPairWrongSasRefusedThenBorrowStreamedAndNotStreamedThenRevoke() async throws {
        #if arch(arm64)
        let arch = "arm64"
        #else
        let arch = "x86_64"
        #endif
        note("mode | \(mode) | arch=\(arch)")
        // --- a wrong code is refused
        do {
            let (lender, qr) = try startLender(port: 21436)
            defer { lender.kill() }
            let (client, registry, _, _) = try newClient()
            let ticket = try await pairDiagnosed(client, qr, lender)
            ticket.approve()
            for _ in 0..<3 { lender.send("000000"); try await Task.sleep(nanoseconds: 300_000_000) }  // three wrong codes end the ceremony on D
            let r = await ticket.result()
            if case .success = r { return XCTFail("a wrong code paired") }
            XCTAssertEqual(registry.pins().count, 0, "nothing is trusted after a refused ceremony")
            note("pair-wrong-sas | refused | registry rows=0")
        }
        // --- the right code pairs; 5 borrows; revoke
        let (lender, qr) = try startLender(port: 21437)
        defer { lender.kill() }
        let (client, registry, dir, _) = try newClient()
        let ticket = try await pairDiagnosed(client, qr, lender)
        note("pair | sas shown by swift=\(ticket.sas)")
        lender.send(digits(ticket.sas))
        ticket.approve()
        let paired = try await ticket.result().get()
        XCTAssertEqual(registry.statusLookup(paired), .known(.paired))
        note("pair-right-sas | paired | pin=\(paired.nodeTag)")

        var joined = 0
        for i in 1...5 {
            let stream = i % 2 == 1
            let body = Array("{\"model\":\"stories15m\",\"max_tokens\":8,\"stream\":\(stream),\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}],\"user\":\"u-\(i)\"}".utf8)
            var got = Data()
            var done: ChatResult?
            for try await e in client.chat(ChatRequest(callerPkg: "it", requestId: "r\(i)", model: "stories15m", body: body, stream: stream, maxTokens: 8, deadlineMs: 60_000)) {
                switch e {
                case let .chunk(b): got.append(contentsOf: b)
                case let .done(r): done = r
                case .head: break
                }
            }
            let res = try XCTUnwrap(done, "borrow \(i) did not complete")
            XCTAssertFalse(got.isEmpty)
            XCTAssertEqual(res.egress, "peer")
            XCTAssertTrue(res.droppedFields.contains("user"))
            // two-sided join on attemptId: this node's infer-sent outcome row and the lender's infer-served row
            let attempt = try XCTUnwrap(res.attemptIds.last)
            let mine = try JsonlSink.read(path: dir + "/mesh-ledger.jsonl").rows.filter { $0.meshKind == .inferSent && $0.phase == .outcome && $0.attemptId == attempt }
            XCTAssertEqual(mine.count, 1)
            let theirs = lender.ledger().filter { $0.member("meshKind")?.stringValue == "infer-served" && $0.member("attemptId")?.stringValue == attempt }
            if !theirs.isEmpty { joined += 1 }
            note("borrow | \(i) | stream=\(stream) | bytes=\(got.count) | joined=\(!theirs.isEmpty)")
        }
        XCTAssertEqual(joined, 5, "every borrow joins on attemptId across the two ledgers")

        // --- revoke
        client.revoke(paired)
        XCTAssertEqual(registry.statusLookup(paired), .known(.revoked))
        XCTAssertEqual(client.openSessionCount(), 0)
        var failed: Error?
        do { for try await _ in client.chat(ChatRequest(callerPkg: "it", requestId: "after", model: "stories15m", body: Array("{}".utf8), stream: false)) {} } catch { failed = error }
        XCTAssertEqual(failed as? MeshClientError, .noProvider)
        note("revoke | revoked pin refused afterwards")
    }

    func testKillBeforeTheFirstTokenFailsOverToASecondLenderAndAKillMidStreamDoesNot() async throws {
        let (a, qrA) = try startLender(["--ttft-ms", "20000"], port: 21438)
        let (b, qrB) = try startLender(port: 21439)
        defer { a.kill(); b.kill() }
        let (client, _, _, _) = try newClient()
        for (lender, qr) in [(a, qrA), (b, qrB)] {
            let t = try await pairDiagnosed(client, qr, lender)
            lender.send(digits(t.sas))
            t.approve()
            _ = try await t.result().get()
        }
        XCTAssertEqual(client.providers().count, 2)
        // A is slow to start: kill it after the offer is on the wire; the request fails over to B (peer-lost)
        let killer = Task { try await Task.sleep(nanoseconds: 1_500_000_000); a.kill() }
        var done: ChatResult?
        for try await e in client.chat(ChatRequest(callerPkg: "it", requestId: "fo", model: "stories15m", body: Array("{\"model\":\"stories15m\",\"max_tokens\":8,\"stream\":true,\"messages\":[]}".utf8), stream: true, deadlineMs: 60_000)) {
            if case let .done(r) = e { done = r }
        }
        killer.cancel()
        XCTAssertEqual(try XCTUnwrap(done).failover, "peer-lost")
        note("failover | killed A before first token | served by B | failover=peer-lost | attempts=\(done!.attemptIds.count)")

        // mid-stream: a lender that dies after 3 tokens, with bytes already delivered: interrupted, never spliced onto the next peer
        let (c, qrC) = try startLender(["--fail-after-tokens", "3", "--decode-tps", "20"], port: 21440)
        defer { c.kill() }
        let (client2, _, _, _) = try newClient()
        let t = try await pairDiagnosed(client2, qrC, c)
        c.send(digits(t.sas))
        t.approve()
        _ = try await t.result().get()
        var delivered = 0
        var err: Error?
        do {
            for try await e in client2.chat(ChatRequest(callerPkg: "it", requestId: "mid", model: "stories15m", body: Array("{\"model\":\"stories15m\",\"max_tokens\":16,\"stream\":true,\"messages\":[]}".utf8), stream: true, deadlineMs: 60_000)) {
                if case let .chunk(b) = e { delivered += b.count }
            }
        } catch { err = error }
        XCTAssertGreaterThan(delivered, 0)
        XCTAssertEqual(err as? MeshClientError, .streamInterrupted)
        note("mid-stream-kill | delivered=\(delivered) | error=streamInterrupted | no splice")
    }

    func testBackgroundNeverDialsAgainstALiveLender() async throws {
        let (lender, qr) = try startLender(port: 21441)
        defer { lender.kill() }
        let fg = ForegroundFlag(true)
        let (client, _, dir, _) = try newClient(foreground: { fg.value })
        let t = try await pairDiagnosed(client, qr, lender)
        lender.send(digits(t.sas))
        t.approve()
        _ = try await t.result().get()
        client.tick()
        fg.value = false
        let before = try JsonlSink.read(path: dir + "/mesh-ledger.jsonl").rows.count
        var failed: Error?
        do { for try await _ in client.chat(ChatRequest(callerPkg: "it", requestId: "bg", model: "stories15m", body: Array("{}".utf8), stream: false)) {} } catch { failed = error }
        XCTAssertEqual(failed as? MeshClientError, .notForeground)
        XCTAssertEqual(try JsonlSink.read(path: dir + "/mesh-ledger.jsonl").rows.count, before, "no row and no byte while the app is in the background")
    }

    /// The dialer maps any failure to mint its TLS identity to the closed DIAL code "refused", which hid a Keychain status (-34018, errSecMissingEntitlement) behind four
    /// "dialFailed(refused)" failures. This test calls the leaf directly, so a Keychain problem on the runner is reported as itself, with its OSStatus.
    func testTheLeafIdentityCanBeMintedInTheRunnersKeychain() throws {
        let leaf = AppleLeaf(nik: ITNik(), service: "xyz.mdhv.asom.mesh.it.\(UUID().uuidString)")
        print("keychain tier for this run: " + KeychainTier.fromEnvironment().label)  // evidence: the tier is recorded, never implied
        do {
            let c = try leaf.current(nowEpochSec: Int64(Date().timeIntervalSince1970))
            XCTAssertNotNil(c.identity)
            // the minted identity must be able to SIGN before any dial is blamed (a TLS 1.3 client signs CertificateVerify with it)
            let probe = KeychainDiagnostics.identityProbe(c.identity)
            note("identity probe | " + probe.joined(separator: " | "))
            XCTAssertTrue(probe.contains { $0.hasPrefix("sign [") && $0.hasSuffix(")") && $0.contains(": ok") }, "the minted identity's key cannot sign:\n  " + probe.joined(separator: "\n  "))
        } catch let IdentityError.keychain(status) {
            let probe = KeychainDiagnostics.probe().joined(separator: "\n  ")
            XCTFail("the leaf identity could not be added to the keychain: OSStatus \(status) (\(SecCopyErrorMessageString(status, nil) as String? ?? "no message"))\nkeychain probe:\n  \(probe)")
        }
    }

    // MARK: W08 client role: hostile servers. (W08ServerMain is a self-contained suite whose hostile servers only talk to its own node, so this test brings its own.)

    func testHostileServersAreRefusedByTheDialer() async throws {
        let (_, registry, _, _) = try newClient()
        let nik = ITNik()
        let leaf = AppleLeaf(nik: nik, service: "xyz.mdhv.asom.mesh.it.\(UUID().uuidString)")
        let clock: @Sendable () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1000) }
        let dialer = RecordingDialer(NetworkPeerDialer(registry: registry, leaf: { try leaf.current(nowEpochSec: $0) }, clock: clock), leaf: leaf, clock: clock, note: { [self] in note($0) })
        let expected = Pin.ofHash([UInt8](repeating: 0xEE, count: 32))!  // not the pin of anything the servers below present
        // The expected refusal code of each case: the pin check for an honest chain with another pin, a failed TLS 1.3 / ALPN handshake for the others.
        let cases: [(String, HostileServer.Kind, String)] = [("honest chain, other pin", .otherPin, "pin-mismatch"), ("TLS 1.2 only", .tls12, "not-tls"), ("wrong ALPN", .wrongAlpn, "not-tls"),
                                                             ("plain TCP", .plainTcp, "not-tls")]
        var refused = 0
        for (label, kind, code) in cases {
            let server = try HostileServer(kind: kind)
            let port = try await server.start()
            defer { server.stop() }
            do {
                _ = try dialer.dial(endpoint: Endpoints.parse("127.0.0.1:\(port)")!, expect: .expectPaired(expected), policy: loopbackPolicy, overlay: false, onReceive: { _ in }, onClose: {})
                XCTFail("the dialer accepted a hostile server: \(label)")
            } catch let f as DialFailure {
                XCTAssertEqual(f.code, code, "\(label): refused for the wrong reason")
                refused += 1
                note("w08-client | \(label) | refused \(f.code) (expected \(code))")
            }
        }
        XCTAssertEqual(refused, cases.count)
    }
}

final class ForegroundFlag: @unchecked Sendable {
    private let lock = NSLock()
    private var v: Bool
    init(_ v: Bool) { self.v = v }
    var value: Bool { get { lock.withLock { v } } set { lock.withLock { v = newValue } } }
}

/// A hostile TLS server for the W08 client role. TEST-ONLY: the only NWListener in this package, and it is in a test target.
final class HostileServer: @unchecked Sendable {
    enum Kind { case otherPin, tls12, wrongAlpn, plainTcp }
    private let kind: Kind
    private var listener: NWListener?
    private let queue = DispatchQueue(label: "hostile")
    private let leaf: AppleLeaf

    init(kind: Kind) throws {
        self.kind = kind
        leaf = AppleLeaf(nik: ITNik(), service: "xyz.mdhv.asom.mesh.it.hostile.\(UUID().uuidString)")
    }

    func start() async throws -> UInt16 {
        let params: NWParameters
        if kind == .plainTcp {
            params = NWParameters.tcp
        } else {
            let tls = NWProtocolTLS.Options()
            let sec = tls.securityProtocolOptions
            let local = try leaf.current(nowEpochSec: Int64(Date().timeIntervalSince1970))
            if let id = sec_identity_create_with_certificates(local.identity, [local.node] as CFArray) { sec_protocol_options_set_local_identity(sec, id) }
            if kind == .tls12 { sec_protocol_options_set_max_tls_protocol_version(sec, .TLSv12) } else { sec_protocol_options_set_min_tls_protocol_version(sec, .TLSv13) }
            sec_protocol_options_add_tls_application_protocol(sec, kind == .wrongAlpn ? "http/1.1" : "asom-mesh/1")
            params = NWParameters(tls: tls)
        }
        let l = try NWListener(using: params, on: .any)
        listener = l
        l.newConnectionHandler = { [queue] c in
            c.start(queue: queue)
            c.send(content: Data("not asom".utf8), completion: .contentProcessed { _ in })
        }
        return try await withCheckedThrowingContinuation { cont in
            l.stateUpdateHandler = { s in
                if case .ready = s, let p = l.port?.rawValue { l.stateUpdateHandler = nil; cont.resume(returning: p) }
                if case let .failed(e) = s { l.stateUpdateHandler = nil; cont.resume(throwing: e) }
            }
            l.start(queue: queue)
        }
    }

    func stop() { listener?.cancel() }
}
/// Wraps the real dialer so every refusal's diagnostic detail (the NWError, whether the verify block ran, the chain length) and an identity sign probe are printed
/// into the evidence log. Test only; the dial result itself is untouched.
private final class RecordingDialer: PeerDialer, @unchecked Sendable {
    let inner: NetworkPeerDialer
    let leaf: AppleLeaf
    let clock: @Sendable () -> Int64
    let note: (String) -> Void
    init(_ inner: NetworkPeerDialer, leaf: AppleLeaf, clock: @escaping @Sendable () -> Int64, note: @escaping (String) -> Void) {
        self.inner = inner; self.leaf = leaf; self.clock = clock; self.note = note
    }

    func dial(endpoint: QrEndpoint, expect: ChainMode, policy: AddressPolicy, overlay: Bool, onReceive: @escaping @Sendable ([UInt8]) -> Void, onClose: @escaping @Sendable () -> Void) throws -> DialedConnection {
        do {
            return try inner.dial(endpoint: endpoint, expect: expect, policy: policy, overlay: overlay, onReceive: onReceive, onClose: onClose)
        } catch let f as DialFailure {
            var extra = ""
            if let c = try? leaf.current(nowEpochSec: clock() / 1000) { extra = " | identity probe: " + KeychainDiagnostics.identityProbe(c.identity).joined(separator: " | ") }
            note("dial refused \(f.code) | \(f.detail)\(extra)")
            throw f
        }
    }
}

#else
import XCTest

final class TestkitIntegrationTests: XCTestCase {
    func testIntegrationRunsOnlyWhereNetworkFrameworkExists() throws { throw XCTSkip("E5 integration needs macOS (Network.framework): CI-ONLY on macos-26") }
}
#endif
