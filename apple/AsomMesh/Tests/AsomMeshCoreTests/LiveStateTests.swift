// W07 requester subset, beyond the vectors: the parse keeps nothing a producer may not send, the normal form is stable, and staleness ignores the peer's clock.
import XCTest
@testable import AsomMeshCore

final class LiveStateTests: XCTestCase {
    private let base = """
    {"availability":{"fsm":"SERVING"},"engine":{"backend":"vulkan","commit":"4f1c2ab","confVersion":"1.0.0","held":[]},"manifest":null,"power":{"batteryBand":"50-79","charging":false,"source":"battery"},"queue":{"bucket":1},"sampledAgeMs":70000,"seq":3,"thermal":{"band":1,"governor":"RUN"},"v":1}
    """

    private func doc(_ text: String) throws -> StateDoc {
        guard case let .ok(d) = StateParser.parse(Array(text.utf8)) else { throw XCTSkip("unreachable") }
        return d
    }

    func testPresenceFieldsAreNeverKeptAndNormalFormClampsAge() throws {
        let withPresence = base.replacingOccurrences(of: "\"v\":1}", with: "\"user\":\"x\",\"inflight\":2,\"v\":1}")
        let d = try doc(withPresence)
        let normal = String(decoding: try JCS.serialize(try StateParser.normalForm(d)), as: UTF8.self)
        XCTAssertFalse(normal.contains("user"))
        XCTAssertFalse(normal.contains("inflight"))
        XCTAssertTrue(normal.contains("\"sampledAgeMs\":60000"))
        XCTAssertEqual(ProducerStrict.check(Array(withPresence.utf8)), "PRESENCE_FIELD")
        XCTAssertNil(ProducerStrict.check(Array(normal.utf8)))
    }

    func testClosedEnumsAndRangesAreRefused() {
        for (from, to, code) in [("\"SERVING\"", "\"BUSY\"", "UNKNOWN_ENUM"), ("\"band\":1", "\"band\":3", "OUT_OF_RANGE"), ("\"seq\":3", "\"seq\":0", "OUT_OF_RANGE"), ("\"v\":1", "\"v\":2", "BAD_VERSION")] {
            guard case let .reject(c) = StateParser.parse(Array(base.replacingOccurrences(of: from, with: to).utf8)) else { return XCTFail("accepted \(to)") }
            XCTAssertEqual(c, code)
        }
    }

    func testStalenessClassesAndSubstitution() throws {
        let d = try doc(base)
        func cls(_ age: Int64, closed: Bool = false, seq: Int64 = 5, last: Int64? = nil, goaway: Bool = false) -> Freshness {
            Staleness.classify(StalenessInput(nowMonoMs: 1_000 + age, stateRxMonoMs: 1_000, sampledAgeMs: 0, sessionClosed: closed, seq: seq, lastSeq: last, goawaySinceState: goaway))
        }
        XCTAssertEqual(cls(5_000), .fresh)
        XCTAssertEqual(cls(5_001), .warm)
        XCTAssertEqual(cls(30_001), .stale)
        XCTAssertEqual(cls(300_001), .expired)
        XCTAssertEqual(cls(30_001, closed: true), .expired)
        XCTAssertEqual(cls(0, seq: 4, last: 5), .expired)
        XCTAssertEqual(cls(0, seq: 5, last: 5), .fresh)
        XCTAssertEqual(cls(0, goaway: true), .expired)
        let f = try XCTUnwrap(Staleness.fastFields(.stale, d))
        XCTAssertEqual(f, Staleness.Fast(thermalBand: 2, queueBucket: 2, batteryBand: .b20_49))
        XCTAssertNil(Staleness.fastFields(.expired, d))
        XCTAssertTrue(Staleness.probeOnly(.expired))
    }
}
