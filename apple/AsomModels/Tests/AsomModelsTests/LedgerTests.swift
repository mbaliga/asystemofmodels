import XCTest
@testable import AsomModels

final class LedgerTests: XCTestCase {
    private var dir: URL!

    override func setUpWithError() throws {
        dir = FileManager.default.temporaryDirectory.appendingPathComponent("ledger-\(UUID().uuidString)", isDirectory: true)
    }

    override func tearDownWithError() throws {
        try? FileManager.default.removeItem(at: dir)
    }

    func testAppendIsDurableAndReadsBack() throws {
        let ledger = AsomLedger(fileUrl: dir.appendingPathComponent("ledger.jsonl"))
        let e1 = DownloadHopEvent(modelId: "m", fileName: "f.gguf", host: "huggingface.co", status: 302, latencyMs: 5, ts: 1000)
        let e2 = DownloadHopEvent(modelId: "m", fileName: "f.gguf", host: "x.cdn.hf.co", status: 200, latencyMs: 9, ts: 2000)
        try ledger.record(e1)
        try ledger.record(e2)
        try ledger.recordLocal(modelId: "m", tokensIn: 4, tokensOut: 16, latencyMs: 300, status: 200, nowMs: 3000)
        let rows = ledger.readAll()
        XCTAssertEqual(rows.map { $0.status }, [302, 200, 200])
        XCTAssertEqual(rows.map { $0.egress }, [.download, .download, .local])
        XCTAssertEqual(rows[0].callerPkg, "asom")
        XCTAssertEqual(rows[0].servedProvider, "huggingface.co")
        XCTAssertEqual(rows[0].servedModel, "f.gguf")
        XCTAssertEqual(rows[0].bytesOut, 0)
        XCTAssertEqual(rows[2].tokensOut, 16)
        // The file really is JSONL: one object per line, newline-terminated.
        let text = try String(contentsOf: dir.appendingPathComponent("ledger.jsonl"), encoding: .utf8)
        XCTAssertEqual(text.split(separator: "\n").count, 3)
        XCTAssertTrue(text.hasSuffix("\n"))
    }

    func testAppendThrowsWhenTheFileCannotBeWritten() throws {
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        // A directory where the file should be: opening it for writing must fail, and the ledger must say so.
        let blocked = dir.appendingPathComponent("ledger.jsonl", isDirectory: true)
        try FileManager.default.createDirectory(at: blocked, withIntermediateDirectories: true)
        let ledger = AsomLedger(fileUrl: blocked)
        let e = DownloadHopEvent(modelId: "m", fileName: "f", host: "h", status: 200, latencyMs: 1, ts: 1)
        XCTAssertThrowsError(try ledger.record(e))
    }

    func testRowJsonKeyOrderAndOmissions() {
        let r = RouteRecord(ts: 5, callerPkg: "asom", requestedModel: "m", servedProvider: "h", servedModel: "f",
                            egress: .download, latencyMs: 7, status: 200)
        XCTAssertEqual(r.jsonLine(),
                       "{\"ts\":5,\"callerPkg\":\"asom\",\"requestedModel\":\"m\",\"servedProvider\":\"h\",\"servedModel\":\"f\",\"egress\":\"download\",\"bytesOut\":0,\"latencyMs\":7,\"status\":200}")
    }

    /// Cross-lane: the rows in Resources/kotlin_route_records.jsonl were produced by the Kotlin toRouteRecord
    /// (see Resources/PROVENANCE.md). The Swift decoder must read them, and a Swift-written row must carry the same fields.
    func testParsesRowsWrittenByTheKotlinLane() throws {
        let text = try String(contentsOf: TestPaths.resources.appendingPathComponent("kotlin_route_records.jsonl"), encoding: .utf8)
        let rows = try text.split(separator: "\n").map { try JSONDecoder().decode(RouteRecord.self, from: Data($0.utf8)) }
        XCTAssertEqual(rows.count, 2)
        XCTAssertEqual(rows[0].status, 302)
        XCTAssertEqual(rows[0].servedProvider, "huggingface.co")
        XCTAssertEqual(rows[1].status, 200)
        XCTAssertEqual(rows[1].servedProvider, "us.aws.cdn.hf.co")
        for r in rows {
            XCTAssertEqual(r.callerPkg, "asom")
            XCTAssertEqual(r.requestedModel, "stories15m")
            XCTAssertEqual(r.servedModel, "stories15M-q4_0.gguf")
            XCTAssertEqual(r.egress, .download, "Kotlin writes DOWNLOAD, Swift reads it case-insensitively")
            XCTAssertEqual(r.bytesOut, 0, "kotlinx omits the default")
            XCTAssertNil(r.tokensIn)
        }
        // The same event through the Swift mapping gives the same logical row.
        let swiftRow = DownloadHopEvent(modelId: "stories15m", fileName: "stories15M-q4_0.gguf", host: "us.aws.cdn.hf.co",
                                        status: 200, latencyMs: 42, ts: 1765238400000).routeRecord(callerPkg: "asom")
        XCTAssertEqual(swiftRow, rows[1])
    }
}
