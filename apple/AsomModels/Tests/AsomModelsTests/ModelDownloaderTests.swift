import XCTest
import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif
@testable import AsomModels

/// The downloader against a loopback HTTP server (cleartext is allowed ONLY to 127.0.0.1 via the internal test flag).
/// Every test here is UNVERIFIED until the linux-swift job of apple-models.yml has run.
final class ModelDownloaderTests: XCTestCase {
    /// Mutable server behaviour, shared with the server threads.
    final class State: @unchecked Sendable {
        private let lock = NSLock()
        private var _data = Data()
        private var _ignoreRange = false
        private var _killAfter = -1
        private var _wrongContentRangeStart = false
        private var _requests: [String] = []
        private var _ranges: [String?] = []
        var port: UInt16 = 0

        var data: Data { get { lock.lock(); defer { lock.unlock() }; return _data } set { lock.lock(); _data = newValue; lock.unlock() } }
        var ignoreRange: Bool { get { lock.lock(); defer { lock.unlock() }; return _ignoreRange } set { lock.lock(); _ignoreRange = newValue; lock.unlock() } }
        var killAfter: Int { get { lock.lock(); defer { lock.unlock() }; return _killAfter } set { lock.lock(); _killAfter = newValue; lock.unlock() } }
        var wrongContentRangeStart: Bool {
            get { lock.lock(); defer { lock.unlock() }; return _wrongContentRangeStart }
            set { lock.lock(); _wrongContentRangeStart = newValue; lock.unlock() }
        }
        var requests: [String] { lock.lock(); defer { lock.unlock() }; return _requests }
        var ranges: [String?] { lock.lock(); defer { lock.unlock() }; return _ranges }
        func note(_ path: String, range: String?) { lock.lock(); _requests.append(path); _ranges.append(range); lock.unlock() }
    }

    private var server: LoopbackServer!
    private let state = State()
    private var root: URL!
    private var layout: ModelLayout!
    private var data = Data()
    private var sha = ""

    override func setUpWithError() throws {
        var bytes = [UInt8](repeating: 0, count: 1_500_000)
        var x: UInt64 = 0x9E3779B97F4A7C15
        for i in 0..<bytes.count {
            x = x &* 6364136223846793005 &+ 1442695040888963407
            bytes[i] = UInt8(truncatingIfNeeded: x >> 33)
        }
        data = Data(bytes)
        sha = try TestEntries.sha256Hex(data)
        state.data = data
        root = FileManager.default.temporaryDirectory.appendingPathComponent("dl-\(UUID().uuidString)", isDirectory: true)
        layout = ModelLayout(root: root.appendingPathComponent("models", isDirectory: true))

        let st = state
        server = LoopbackServer { req in
            switch req.path {
            case "/start":
                st.note("/start", range: req.range)
                return .init(status: 302, headers: [("Location", "/data")])
            case "/bad":
                st.note("/bad", range: req.range)
                return .init(status: 302, headers: [("Location", "http://localhost:\(st.port)/data")])
            case "/loop":
                st.note("/loop", range: req.range)
                return .init(status: 302, headers: [("Location", "/loop")])
            case "/missing":
                st.note("/missing", range: req.range)
                return .init(status: 404)
            default:
                st.note("/data", range: req.range)
                let body = st.data
                var start = 0
                var resp = LoopbackServer.Response(status: 200)
                if let range = req.range, !st.ignoreRange, let eq = range.firstIndex(of: "="),
                   let dash = range.firstIndex(of: "-"), let s = Int(range[range.index(after: eq)..<dash]) {
                    start = s
                    let lie = st.wrongContentRangeStart
                    st.wrongContentRangeStart = false
                    let advertised = lie ? start + 1 : start
                    resp.status = 206
                    resp.headers = [("Content-Range", "bytes \(advertised)-\(body.count - 1)/\(body.count)")]
                }
                resp.body = body.subdata(in: start..<body.count)
                if st.killAfter >= 0 { resp.closeAfter = st.killAfter }
                return resp
            }
        }
        try server.start()
        state.port = server.port
    }

    override func tearDownWithError() throws {
        server.stop()
        try? FileManager.default.removeItem(at: root)
    }

    // MARK: helpers

    private var port: UInt16 { server.port }

    private func entry(path: String = "/start", hosts: [String] = ["127.0.0.1"], sha256: String? = nil, bytes: Int? = nil,
                       urlOverride: String? = nil) throws -> ModelEntry {
        try TestEntries.entry(url: urlOverride ?? "http://127.0.0.1:\(port)\(path)", sha256: sha256 ?? sha,
                              bytes: bytes ?? data.count, hosts: hosts)
    }

    /// Records events together with the number of body bytes consumed at the moment each row was written.
    final class RecordingLedger: DownloadLedger, @unchecked Sendable {
        private let lock = NSLock()
        private var _events: [DownloadHopEvent] = []
        private var _bodyAtRecord: [Int] = []
        let body = Counter()
        var failOnCall: Int? // 1-based index of the call that throws
        private var calls = 0

        func record(_ event: DownloadHopEvent) throws {
            lock.lock()
            calls += 1
            let n = calls
            let fail = failOnCall == n
            if !fail {
                _events.append(event)
                _bodyAtRecord.append(body.value)
            }
            lock.unlock()
            if fail { throw LedgerError.cannotWrite("injected failure on call \(n)") }
        }

        var events: [DownloadHopEvent] { lock.lock(); defer { lock.unlock() }; return _events }
        var bodyAtRecord: [Int] { lock.lock(); defer { lock.unlock() }; return _bodyAtRecord }
    }

    private func makeDownloader(_ ledger: RecordingLedger, wifiOnly: Bool = true, allowLoopback: Bool = true,
                                free: @escaping @Sendable (URL) -> Int64 = { _ in Int64.max }) -> ModelDownloader {
        let d = ModelDownloader(ledger: ledger, wifiOnly: wifiOnly, clock: { Int64(Date().timeIntervalSince1970 * 1000) },
                                freeSpace: free, allowLoopbackHttpForTests: allowLoopback)
        let counter = ledger.body
        d.bodyObserver = { counter.add($0) }
        return d
    }

    // MARK: tests

    func test302Then200WritesTwoRowsInOrderBothBeforeAnyBodyByte() async throws {
        let ledger = RecordingLedger()
        let r = await makeDownloader(ledger).download(entry: try entry(), layout: layout)
        guard case .ok(let file, let gotSha, let bytes) = r else { return XCTFail("expected ok, got \(r)") }
        XCTAssertEqual(gotSha, sha)
        XCTAssertEqual(bytes, Int64(data.count))
        XCTAssertEqual(ledger.events.map { $0.status }, [302, 200])
        XCTAssertEqual(ledger.bodyAtRecord, [0, 0], "a row must be durable before the body is consumed")
        XCTAssertEqual(ledger.events.map { $0.host }, ["127.0.0.1", "127.0.0.1"])
        XCTAssertEqual(ledger.events[0].fileName, "start")
        XCTAssertEqual(ledger.events.map { $0.modelId }, ["m1", "m1"])
        XCTAssertEqual(try Data(contentsOf: file), data)
        XCTAssertFalse(FileManager.default.fileExists(atPath: layout.part("m1").path))
        let verified = try String(contentsOf: layout.verified("m1"), encoding: .utf8)
        XCTAssertTrue(verified.contains(sha) && verified.contains("\"modelId\":\"m1\"") && verified.contains("verifiedAt"))
        XCTAssertEqual(ledger.body.value, data.count)
        XCTAssertTrue(ModelStore(layout: layout).isVerified(try entry()))
    }

    func testResumeAfterAMidStreamKillUsesRangeAgainstTheOriginalUrl() async throws {
        state.killAfter = 400_000
        let ledger = RecordingLedger()
        let first = await makeDownloader(ledger).download(entry: try entry(), layout: layout)
        XCTAssertEqual(first, .http(0))
        let partLen = ModelDownloader.fileSize(layout.part("m1"))
        XCTAssertTrue(partLen > 0 && partLen < Int64(data.count), "part kept: \(partLen)")
        XCTAssertFalse(FileManager.default.fileExists(atPath: layout.weights("m1").path))

        state.killAfter = -1
        let before = state.requests.count
        let second = await makeDownloader(ledger).download(entry: try entry(), layout: layout)
        guard case .ok = second else { return XCTFail("expected ok, got \(second)") }
        let newRequests = Array(state.requests.dropFirst(before))
        XCTAssertEqual(newRequests, ["/start", "/data"], "the resume goes to the ORIGINAL url and re-redirects")
        XCTAssertEqual(state.ranges.last ?? nil, "bytes=\(partLen)-")
        XCTAssertEqual(try Data(contentsOf: layout.weights("m1")), data)
        // two rows for the first run (302, 200) and two for the resume (302, 206)
        XCTAssertEqual(ledger.events.map { $0.status }, [302, 200, 302, 206])
    }

    func testTamperedBodyIsRefusedAndNothingIsInstalled() async throws {
        var bad = data
        bad[bad.count / 2] ^= 0xFF
        state.data = bad
        let ledger = RecordingLedger()
        let r = await makeDownloader(ledger).download(entry: try entry(), layout: layout)
        guard case .hashMismatch(let expected, let actual) = r else { return XCTFail("expected hashMismatch, got \(r)") }
        XCTAssertEqual(expected, sha)
        XCTAssertNotEqual(actual, sha)
        XCTAssertFalse(FileManager.default.fileExists(atPath: layout.weights("m1").path))
        XCTAssertFalse(FileManager.default.fileExists(atPath: layout.part("m1").path))
        XCTAssertFalse(FileManager.default.fileExists(atPath: layout.verified("m1").path))
    }

    func testWrongSizeIsRefused() async throws {
        let r = await makeDownloader(RecordingLedger()).download(entry: try entry(bytes: data.count - 10), layout: layout)
        guard case .sizeMismatch(let expected, _) = r else { return XCTFail("expected sizeMismatch, got \(r)") }
        XCTAssertEqual(expected, Int64(data.count - 10))
        XCTAssertFalse(FileManager.default.fileExists(atPath: layout.weights("m1").path))
    }

    func testUnlistedStartHostIsRefusedBeforeAnyRequestOrRow() async throws {
        let ledger = RecordingLedger()
        let before = state.requests.count
        let r = await makeDownloader(ledger).download(entry: try entry(hosts: ["example.com"]), layout: layout)
        guard case .hostRefused(let host, _) = r else { return XCTFail("expected hostRefused, got \(r)") }
        XCTAssertEqual(host, "127.0.0.1")
        XCTAssertTrue(ledger.events.isEmpty)
        XCTAssertEqual(state.requests.count, before, "no request may leave for an unlisted host")
    }

    func testRedirectToAnUnlistedHostIsRefusedAfterItsRowAndBeforeTheNextRequest() async throws {
        let ledger = RecordingLedger()
        let r = await makeDownloader(ledger).download(entry: try entry(path: "/bad"), layout: layout)
        guard case .hostRefused(let host, _) = r else { return XCTFail("expected hostRefused, got \(r)") }
        XCTAssertEqual(host, "localhost")
        XCTAssertEqual(ledger.events.map { $0.status }, [302], "the redirect hop is a network event and has its row")
        XCTAssertFalse(state.requests.contains("/data"), "the refused redirect target must never be requested")
        XCTAssertEqual(ledger.body.value, 0)
    }

    func testCleartextToANonLoopbackHostIsRefusedEvenWithTheTestFlag() async throws {
        let ledger = RecordingLedger()
        let e = try entry(hosts: ["example.com"], urlOverride: "http://example.com/data")
        let r = await makeDownloader(ledger).download(entry: e, layout: layout)
        guard case .hostRefused(_, let reason) = r else { return XCTFail("expected hostRefused, got \(r)") }
        XCTAssertTrue(reason.contains("cleartext"), reason)
        XCTAssertTrue(ledger.events.isEmpty)
    }

    func testProductionDownloaderRefusesLoopbackHttp() async throws {
        let ledger = RecordingLedger()
        let r = await makeDownloader(ledger, allowLoopback: false).download(entry: try entry(), layout: layout)
        guard case .hostRefused(_, let reason) = r else { return XCTFail("expected hostRefused, got \(r)") }
        XCTAssertTrue(reason.contains("cleartext"), reason)
    }

    func testLedgerFailureOnTheFirstRowBlocksTheTransfer() async throws {
        let ledger = RecordingLedger()
        ledger.failOnCall = 1
        let r = await makeDownloader(ledger).download(entry: try entry(), layout: layout)
        guard case .ledgerUnavailable = r else { return XCTFail("expected ledgerUnavailable, got \(r)") }
        XCTAssertEqual(ledger.body.value, 0, "zero body bytes may be consumed")
        XCTAssertFalse(state.requests.contains("/data"), "the redirect must not be followed without its row")
        XCTAssertFalse(FileManager.default.fileExists(atPath: layout.weights("m1").path))
    }

    func testLedgerFailureOnTheBodyRowBlocksTheBody() async throws {
        let ledger = RecordingLedger()
        ledger.failOnCall = 2
        let r = await makeDownloader(ledger).download(entry: try entry(), layout: layout)
        guard case .ledgerUnavailable = r else { return XCTFail("expected ledgerUnavailable, got \(r)") }
        XCTAssertEqual(ledger.body.value, 0, "zero body bytes may be consumed")
        XCTAssertFalse(FileManager.default.fileExists(atPath: layout.weights("m1").path))
        XCTAssertEqual(ModelDownloader.fileSize(layout.part("m1")), 0)
    }

    func testServerThatIgnoresRangeRestartsFromZero() async throws {
        state.killAfter = 300_000
        let ledger = RecordingLedger()
        _ = await makeDownloader(ledger).download(entry: try entry(), layout: layout)
        XCTAssertGreaterThan(ModelDownloader.fileSize(layout.part("m1")), 0)
        state.killAfter = -1
        state.ignoreRange = true
        let r = await makeDownloader(ledger).download(entry: try entry(), layout: layout)
        guard case .ok = r else { return XCTFail("expected ok, got \(r)") }
        XCTAssertEqual(try Data(contentsOf: layout.weights("m1")), data)
    }

    func testBadContentRangeStartRestartsOnce() async throws {
        state.killAfter = 300_000
        let ledger = RecordingLedger()
        _ = await makeDownloader(ledger).download(entry: try entry(), layout: layout)
        state.killAfter = -1
        state.wrongContentRangeStart = true
        let r = await makeDownloader(ledger).download(entry: try entry(), layout: layout)
        guard case .ok = r else { return XCTFail("expected ok, got \(r)") }
        XCTAssertEqual(try Data(contentsOf: layout.weights("m1")), data)
    }

    func testHttpErrorIsTyped() async throws {
        let r = await makeDownloader(RecordingLedger()).download(entry: try entry(path: "/missing"), layout: layout)
        XCTAssertEqual(r, .http(404))
    }

    func testRedirectLoopIsStopped() async throws {
        let ledger = RecordingLedger()
        let r = await makeDownloader(ledger).download(entry: try entry(path: "/loop"), layout: layout)
        guard case .hostRefused(_, let reason) = r else { return XCTFail("expected hostRefused, got \(r)") }
        XCTAssertTrue(reason.contains("redirects"), reason)
        XCTAssertGreaterThanOrEqual(ledger.events.count, ModelDownloader.maxHops)
    }

    func testInsufficientStorage() async throws {
        let r = await makeDownloader(RecordingLedger(), free: { _ in 10 }).download(entry: try entry(), layout: layout)
        XCTAssertEqual(r, .insufficientStorage(needed: Int64(data.count), free: 10))
    }

    func testCancelledBeforeStartWritesNoRowAndSendsNoRequest() async throws {
        let ledger = RecordingLedger()
        let token = CancelToken()
        token.cancel()
        let before = state.requests.count
        let r = await makeDownloader(ledger).download(entry: try entry(), layout: layout, cancel: token)
        XCTAssertEqual(r, .cancelled)
        XCTAssertTrue(ledger.events.isEmpty)
        XCTAssertEqual(state.requests.count, before)
    }

    func testImportRequiresASizeAndShaMatch() throws {
        let ledger = RecordingLedger()
        let d = makeDownloader(ledger)
        let src = root.appendingPathComponent("import.gguf")
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        try data.write(to: src)
        let ok = d.importLocalFile(src, entry: try entry(), layout: layout)
        guard case .ok = ok else { return XCTFail("expected ok, got \(ok)") }
        XCTAssertTrue(ledger.events.isEmpty, "an offline import is not a network event")
        XCTAssertEqual(try Data(contentsOf: layout.weights("m1")), data)

        var bad = data
        bad[0] ^= 1
        let badSrc = root.appendingPathComponent("bad.gguf")
        try bad.write(to: badSrc)
        let layout2 = ModelLayout(root: root.appendingPathComponent("models2", isDirectory: true))
        guard case .hashMismatch = d.importLocalFile(badSrc, entry: try entry(), layout: layout2) else { return XCTFail("expected hashMismatch") }
        XCTAssertFalse(FileManager.default.fileExists(atPath: layout2.weights("m1").path))
        guard case .sizeMismatch = d.importLocalFile(src, entry: try entry(bytes: 5), layout: layout2) else { return XCTFail("expected sizeMismatch") }
    }

    func testWifiOnlySetsEveryRestriction() {
        let on = NetworkPolicy.makeConfiguration(wifiOnly: true)
        XCTAssertFalse(on.allowsCellularAccess)
        let off = NetworkPolicy.makeConfiguration(wifiOnly: false)
        XCTAssertTrue(off.allowsCellularAccess)
        #if canImport(Darwin)
        XCTAssertFalse(on.allowsExpensiveNetworkAccess)
        XCTAssertFalse(on.allowsConstrainedNetworkAccess)
        XCTAssertTrue(off.allowsExpensiveNetworkAccess)
        XCTAssertTrue(off.allowsConstrainedNetworkAccess)
        #endif
        XCTAssertNil(on.identifier, "a default configuration, never a background one")
    }
}
