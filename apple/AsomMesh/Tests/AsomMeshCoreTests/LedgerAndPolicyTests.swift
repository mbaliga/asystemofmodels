import XCTest
@testable import AsomMeshCore

final class LedgerAndPolicyTests: XCTestCase {
    private func tmp(_ name: String) -> String {
        let dir = NSTemporaryDirectory() + "asom-mesh-tests-\(getpid())"
        try? FileManager.default.createDirectory(atPath: dir, withIntermediateDirectories: true)
        let path = dir + "/" + name + "-\(UInt32.random(in: 0...UInt32.max))"
        addTeardownBlock { try? FileManager.default.removeItem(atPath: path) }
        return path
    }

    private func dialRow(_ phase: LedgerPhase = .intent) -> RouteRow {
        RouteRow(ts: 1, callerPkg: "peer:abc", requestedModel: "", egress: .peer, status: phase == .intent ? 0 : 200, attemptId: "sid", phase: phase, meshKind: .dial,
                 bytesIn: phase == .intent ? nil : 0, meshCode: phase == .intent ? nil : "connected", destAddr: "192.168.1.2:11436", addrSource: "qr",
                 overheadBytes: phase == .intent ? nil : 8192, overheadBasis: phase == .intent ? nil : .estimated, sessionId: "sid")
    }

    // MARK: JSONL sink

    func testTheLedgerFileIsOwnerOnlyAndRowsRoundTrip() throws {
        let path = tmp("ledger.jsonl")
        let sink = try JsonlSink(path: path)
        try sink.append(dialRow(.intent))
        try sink.append(dialRow(.outcome))
        var st = stat()
        XCTAssertEqual(lstat(path, &st), 0)
        XCTAssertEqual(st.st_mode & 0o777, 0o600)
        let read = try JsonlSink.read(path: path)
        XCTAssertEqual(read.rows, [dialRow(.intent), dialRow(.outcome)])
        XCTAssertEqual(read.tornTailBytes, 0)
    }

    func testEveryColumnIsPresentOnEveryRowInTheColumnOrderOfTheContract() throws {
        let path = tmp("cols.jsonl")
        let sink = try JsonlSink(path: path)
        try sink.append(dialRow(.intent))
        let line = String(decoding: try Data(contentsOf: URL(fileURLWithPath: path)), as: UTF8.self)
        guard case let .success(v) = StrictJSON.parse(Array(line.utf8.dropLast())) else { return XCTFail() }
        XCTAssertEqual(Set(v.members!.map(\.name)), Set(RouteRow.columns))
        XCTAssertEqual(v.members!.count, 34, "13 v1 columns, 20 mesh columns, sessionId")
    }

    func testAnExistingFileIsTightenedTo0600AndATornTailIsTruncated() throws {
        let path = tmp("torn.jsonl")
        let first = String(decoding: dialRow(.intent).toRowBytes(), as: UTF8.self) + "\n"
        try (first + "{\"half\":").write(toFile: path, atomically: false, encoding: .utf8)
        chmod(path, 0o644)
        let sink = try JsonlSink(path: path)
        var st = stat()
        lstat(path, &st)
        XCTAssertEqual(st.st_mode & 0o777, 0o600)
        try sink.append(dialRow(.outcome))
        let read = try JsonlSink.read(path: path)
        XCTAssertEqual(read.rows.count, 2, "the torn tail never merges onto a new row")
        XCTAssertEqual(read.tornTailBytes, 0)
    }

    func testASymbolicLinkAsTheLedgerPathIsRefused() throws {
        let target = tmp("target.jsonl")
        FileManager.default.createFile(atPath: target, contents: nil)
        let link = tmp("link.jsonl")
        XCTAssertEqual(symlink(target, link), 0)
        XCTAssertThrowsError(try JsonlSink(path: link))
    }

    func testAFailedFsyncThrowsAndRollsTheFileBack() throws {
        let path = tmp("fsync.jsonl")
        let failing = FailFlag()
        let sink = try JsonlSink(path: path, force: { fd in failing.value ? false : JsonlSink.defaultForce(fd) })
        try sink.append(dialRow(.intent))
        failing.value = true
        XCTAssertThrowsError(try sink.append(dialRow(.outcome))) { XCTAssertTrue($0 is LedgerWriteError) }
        failing.value = false
        XCTAssertEqual(try JsonlSink.read(path: path).rows.count, 1, "the row that was not durable is not in the file")
        try sink.append(dialRow(.outcome))
        XCTAssertEqual(try JsonlSink.read(path: path).rows.count, 2)
    }

    func testAMalformedRowIsRefusedByEverySink() throws {
        var bad = dialRow(.intent)
        bad.bytesOut = 5  // an intent row carries no bytes
        XCTAssertThrowsError(try MemorySink().append(bad))
        XCTAssertThrowsError(try JsonlSink(path: tmp("bad.jsonl")).append(bad))
    }

    func testRowValidationEnforcesTheMeshRules() {
        var r = dialRow(.outcome)
        XCTAssertTrue(r.violations().isEmpty)
        r.egress = .cloud
        XCTAssertFalse(r.violations().isEmpty, "every mesh row has egress peer")
        r = dialRow(.outcome)
        r.meshCode = "free text from a peer"
        XCTAssertFalse(r.violations().isEmpty, "a DIAL outcome code is a closed code")
        r = dialRow(.outcome)
        r.destAddr = nil
        XCTAssertFalse(r.violations().isEmpty, "a DIAL row carries destAddr")
        r = RouteRow(ts: 1, callerPkg: "peer:x", requestedModel: "", egress: .peer, status: 200, meshKind: .control, bytesIn: 0, meshCode: "ERROR:not-in-the-set", sessionId: "s")
        XCTAssertFalse(r.violations().isEmpty, "a CONTROL meshCode comes from the closed sets")
    }

    func testARowDecodesStrictlyAndRejectsUnknownMembers() {
        let bytes = dialRow(.outcome).toRowBytes()
        guard case let .success(v) = StrictJSON.parse(bytes) else { return XCTFail() }
        XCTAssertNotNil(RouteRow.fromRow(v))
        guard case var .object(m) = v else { return XCTFail() }
        m.append(JMember(name: "extra", value: .int(1)))
        XCTAssertNil(RouteRow.fromRow(.object(m)))
    }

    // MARK: closed codes (no peer text in a row)

    func testReceivedErrorAndGoawayTextCollapseToTheClosedSets() {
        XCTAssertEqual(ClosedCodes.errorCode("PEER_BUSY"), "PEER_BUSY")
        XCTAssertEqual(ClosedCodes.errorCode("<script>alert(1)</script>"), "UNKNOWN")
        XCTAssertEqual(ClosedCodes.errorCode("peer_busy"), "UNKNOWN", "a code that only resembles a member is not a member")
        XCTAssertEqual(ClosedCodes.goawayReason("idle"), "idle")
        XCTAssertEqual(ClosedCodes.goawayReason("192.168.1.9 is down"), "unknown")
    }

    // MARK: address policy

    func testProductionPolicyRejectsLoopbackEverywhereItIsPublic() {
        let ids = [testPin(1)].map { $0.nodeId }
        let uri = "asom-pair:1?k=\(ids[0])&a=127.0.0.1:11436&s=\(Base64Strict.encodeURL([UInt8](repeating: 1, count: 32)))&x=1790000120&n=Dell"
        guard case let .reject(code, _) = QrUri.parse(uri, nowSec: 1_790_000_000) else { return XCTFail("a loopback QR was accepted") }
        XCTAssertEqual(code, .addressNotEligible)
        XCTAssertEqual(DestinationEligibility.check(addr: "127.0.0.1", port: 11436, source: .user), .refused("NOT_PRIVATE"))
        XCTAssertEqual(DestinationEligibility.check(addr: "::1", port: 11436, source: .hello), .refused("NOT_PRIVATE"))
        XCTAssertFalse(HelloEndpoints.eligible(try! Endpoint(addr: "127.0.0.1", port: 11436, via: .lan)))
        XCTAssertFalse(AddressPolicy.mesh.allowsLoopback)
        for source in [EndpointSource.qr, .hello, .user, .lastKnown] {
            XCTAssertEqual(DestinationEligibility.check(addr: "127.0.0.1", port: 1, source: source), .refused("NOT_PRIVATE"))
        }
    }

    func testTheLoopbackPolicyExistsOnlyBehindTestableImport() {
        XCTAssertTrue(AddressPolicy.meshPlusLoopbackForTests().allowsLoopback)
        XCTAssertEqual(DestinationEligibility.check(addr: "127.0.0.1", port: 1, source: .qr, policy: .meshPlusLoopbackForTests()), .eligible)
    }

    func testALoopbackPathIsLanOnlyForAnEligibleAddressOfThisHostsOwnInterface() {
        let own: Set<String> = ["192.168.64.1", "fe80::1c2d:3e4f:5a6b:7c8d", "127.0.0.1", "::1", "100.101.7.9", "8.8.8.8"]
        // the runner's own en0 address, dialled by a simulator on the same host
        XCTAssertTrue(SameHostRouting.loopbackPathIsLan(addr: "192.168.64.1", port: 11436, policy: .mesh, ownInterfaceAddresses: own))
        XCTAssertTrue(SameHostRouting.loopbackPathIsLan(addr: "fe80::1c2d:3e4f:5a6b:7c8d", port: 11436, policy: .mesh, ownInterfaceAddresses: own))
        // an eligible address that is NOT on this host stays a refusal
        XCTAssertFalse(SameHostRouting.loopbackPathIsLan(addr: "192.168.64.2", port: 11436, policy: .mesh, ownInterfaceAddresses: own))
        // loopback, public and the overlay range stay refused even if a caller put them in the set
        for a in ["127.0.0.1", "::1", "8.8.8.8", "100.101.7.9", "0.0.0.0"] {
            XCTAssertFalse(SameHostRouting.loopbackPathIsLan(addr: a, port: 11436, policy: .mesh, ownInterfaceAddresses: own), a)
        }
        XCTAssertFalse(SameHostRouting.loopbackPathIsLan(addr: "192.168.64.1", port: 11436, policy: .mesh, ownInterfaceAddresses: []))
        XCTAssertFalse(SameHostRouting.loopbackPathIsLan(addr: "192.168.64.1", port: 0, policy: .mesh, ownInterfaceAddresses: own))
    }

    func testOverlayRangeNeedsTheSelectedOverlayInterface() {
        XCTAssertEqual(DestinationEligibility.check(addr: "100.101.7.9", port: 11436, source: .qr), .refused("OVERLAY_NOT_SELECTED"))
        XCTAssertEqual(DestinationEligibility.check(addr: "100.101.7.9", port: 11436, source: .qr, overlaySelected: true), .eligible)
    }

    func testPublicWildcardMulticastAndMappedAddressesAreRefused() {
        XCTAssertEqual(DestinationEligibility.check(addr: "8.8.8.8", port: 1, source: .user), .refused("NOT_PRIVATE"))
        XCTAssertEqual(DestinationEligibility.check(addr: "0.0.0.0", port: 1, source: .user), .refused("WILDCARD"))
        XCTAssertEqual(DestinationEligibility.check(addr: "224.0.0.251", port: 1, source: .user), .refused("MULTICAST"))
        XCTAssertEqual(DestinationEligibility.check(addr: "::ffff:192.168.1.1", port: 1, source: .user), .refused("NOT_AN_IP_LITERAL"))
        XCTAssertEqual(DestinationEligibility.check(addr: "fe80::1%en0", port: 1, source: .user), .refused("ZONE_ID"))
    }

    func testMeshDoesNotExposeAnyListenerOrBrowserSymbol() throws {
        // a source-level guard; CI repeats it with grep over the shipped targets
        let root = VectorsRoot.sources
        let enumerator = FileManager.default.enumerator(atPath: root)!
        var offenders: [String] = []
        for case let rel as String in enumerator where rel.hasSuffix(".swift") && !rel.hasPrefix("AsomMeshConformance") {
            let text = try String(contentsOfFile: root + "/" + rel, encoding: .utf8)
            for banned in ["NWListener", "NWBrowser", "SecTrustEvaluate", "SecTrustEvaluateWithError", "locSeed(", "locKey"] where text.contains(banned) && !isComment(text, banned) {
                offenders.append("\(rel): \(banned)")
            }
        }
        XCTAssertEqual(offenders, [])
    }

    private func isComment(_ text: String, _ symbol: String) -> Bool {
        text.split(separator: "\n").filter { $0.contains(symbol) }.allSatisfy { $0.trimmingCharacters(in: .whitespaces).hasPrefix("//") }
    }
}

enum VectorsRoot {
    static var sources: String {
        var url = URL(fileURLWithPath: #filePath)
        for _ in 0..<2 { url.deleteLastPathComponent() }  // .../AsomMesh/Tests
        url.deleteLastPathComponent()
        return url.appendingPathComponent("Sources").path
    }
}

final class FailFlag: @unchecked Sendable {
    private let lock = NSLock()
    private var v = false
    var value: Bool { get { lock.withLock { v } } set { lock.withLock { v = newValue } } }
}
