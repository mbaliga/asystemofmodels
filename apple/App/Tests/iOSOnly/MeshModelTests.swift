import XCTest
#if canImport(AsomMobile)
// AsomMesh modules arrive re-exported by AsomMobile (iOS/MeshModel.swift); this test bundle links no AsomMesh product itself (see the note there).
@testable import AsomMobile
#else
import AsomMeshClient
import AsomMeshCore
@testable import MeshModelUnderTest
#endif

/// Unit tests of the pure logic behind the requester screens. The same file runs on Linux (apple/App/ci/typecheck_mesh_model.sh) and in AsomMobileTests.
final class MeshModelTests: XCTestCase {
    func testTheAmendmentCopySaysWhatIsNeverSentAndThatThisIsARequesterOnly() {
        let c = MeshCopy.amendment3
        XCTAssertTrue(c.contains("requester only"))
        XCTAssertTrue(c.contains("never lends"))
        XCTAssertTrue(c.contains("never listens"))
        XCTAssertTrue(c.contains("written to your ledger first"))
        XCTAssertTrue(c.contains("Nothing is uploaded anywhere"))
        XCTAssertFalse(c.lowercased().contains("watch"), "the watch note is its own line, not part of the consent text")
        XCTAssertTrue(MeshCopy.watchNote.contains("OD-S3-12"))
    }

    func testProviderStatesCarryAGlyphAndAWordEach() {
        let all: [ProviderState] = [.paired, .cooling, .off, .suspended, .revoked]
        XCTAssertEqual(Set(all.map { $0.symbolName }).count, all.count, "five states, five shapes")
        XCTAssertEqual(Set(all.map { $0.word }).count, all.count, "five states, five words")
        for s in all { XCTAssertFalse(s.symbolName.isEmpty); XCTAssertFalse(s.word.isEmpty) }
    }

    func testPreviewRefusesGarbageBeforeAnyDial() {
        XCTAssertEqual(PairingPreview.inspect("", nowSec: 0), .refused("Paste or scan a pairing link first."))
        XCTAssertEqual(PairingPreview.inspect("https://example.com/x", nowSec: 0), .refused("That is not an asom pairing link."))
        if case .ready = PairingPreview.inspect("asom-pair:v=1&x=1", nowSec: 0) { XCTFail("a link with no pin or endpoints must not preview") }
    }

    func testAnswerAccumulatorReadsAnSseStreamSplitAnywhere() {
        var a = AnswerAccumulator(streamed: true)
        let sse = "data: {\"choices\":[{\"delta\":{\"content\":\"Hel\"}}]}\n\ndata: {\"choices\":[{\"delta\":{\"content\":\"lo\"}}]}\n\ndata: [DONE]\n\n"
        let bytes = Array(sse.utf8)
        for i in stride(from: 0, to: bytes.count, by: 7) { a.feed(Array(bytes[i..<min(i + 7, bytes.count)])) }
        a.finish()
        XCTAssertEqual(a.text, "Hello")
    }

    func testAnswerAccumulatorReadsOneCompletionObject() {
        var a = AnswerAccumulator(streamed: false)
        a.feed(Array("{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"whole\"}}]}".utf8))
        a.finish()
        XCTAssertEqual(a.text, "whole")
    }

    func testAnswerAccumulatorSkipsAMalformedPieceAndTheInterruptedEvent() {
        var a = AnswerAccumulator(streamed: true)
        a.feed(Array("data: {not json}\ndata: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\ndata: {\"error\":{\"code\":\"MESH_STREAM_INTERRUPTED\"}}\n".utf8))
        a.finish()
        XCTAssertEqual(a.text, "ok")
    }

    func testTheTryBodyCarriesTheOfferedModelAndOnlyTheAllowListedFields() {
        let b = TryBody.make(model: "stories15m", prompt: "hi \"there\"", stream: true, maxTokens: 24)
        let obj = try? JSONSerialization.jsonObject(with: Data(b)) as? [String: Any]
        XCTAssertEqual(obj?["model"] as? String, "stories15m")
        XCTAssertEqual(obj?["stream"] as? Bool, true)
        XCTAssertEqual(obj?["max_tokens"] as? Int, 24)
        XCTAssertEqual(Set(obj?.keys.map { $0 } ?? []), ["model", "stream", "max_tokens", "messages"])
        XCTAssertEqual(TryBody.validModelId(" stories15m "), "stories15m")
        XCTAssertNil(TryBody.validModelId("not a model id!"))
        XCTAssertNil(TryBody.validModelId(""))
    }

    func testEveryErrorHasWordsAndFailoverNamesItsReason() {
        XCTAssertTrue(MeshWording.error(MeshClientError.noProvider).hasPrefix("No provider"))
        XCTAssertEqual(MeshWording.error(MeshClientError.streamInterrupted), "The answer was interrupted. It is not sent to another device.")
        XCTAssertNotNil(MeshWording.failover("peer-lost"))
        XCTAssertNotNil(MeshWording.failover("peer-unavailable"))
        XCTAssertNil(MeshWording.failover(nil))
        for r in QrReject.allCases { XCTAssertFalse(MeshWording.qrReject(r).isEmpty) }
        for r in [AbortReason.declinedLocal, .declinedRemote, .triesExhausted, .transcriptMismatch, .timeout, .windowExpired, .connectionLost, .peerExists, .revokedPeer, .cancelled] {
            XCTAssertTrue(MeshWording.abort(r).lowercased().contains("pair"), "\(r)")
        }
    }

    func testALedgerLineShowsTheFullAttemptIdTheJoinKey() {
        let row = RouteRow(ts: 1, callerPkg: "self-ui:ios", requestedModel: "stories15m", egress: .peer, status: 200, attemptId: "AbCdEfGhIjKlMnOpQrStUv", phase: .outcome,
                           peerAlias: "ABCDEFGHIJKLMNOP", meshKind: .inferSent, bytesIn: 120, sessionId: "s")
        let t = LedgerLine.text(row)
        XCTAssertTrue(t.contains("infer-sent"))
        XCTAssertTrue(t.contains("attempt AbCdEfGhIjKlMnOpQrStUv"))
        XCTAssertTrue(t.contains("peer ABCDEFGHIJKLMNOP"))
        XCTAssertTrue(t.contains("status 200"))
    }
}
