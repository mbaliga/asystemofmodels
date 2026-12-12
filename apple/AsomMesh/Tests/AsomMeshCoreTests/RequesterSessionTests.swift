import XCTest
@testable import AsomMeshCore

/// The requester session over an in-memory lender: the happy path, every refusal, and the fail-closed ledger order.
final class RequesterSessionTests: XCTestCase {
    private let model = "qwen3-8b"
    private func spec(stream: Bool = true, deadline: Int64 = 60_000) -> OfferSpec {
        OfferSpec(callerPkg: "xyz.mdhv.asom.ios", requestId: "req-1", attemptIndex: 0, model: model, deadlineMs: deadline, estTokensIn: 10, maxTokens: 256, stream: stream)
    }

    /// A lender that serves: ACCEPT, then (after the body) HEAD, two chunks, END.
    private func serving(_ rig: Rig, model: String? = nil, headModel: String? = nil) {
        let served = model ?? self.model
        rig.lender.script = { l, f in
            switch f.type {
            case FrameTypes.hello:
                let ack = try! HelloAck(endpoints: [], features: [], granted: [.infer, .state], limits: Limits(idleUnloadMs: 300_000, maxBodyBytes: 8_388_608, maxConcurrent: 4, maxTokens: 4096, rpm: 30),
                                        nodeId: rig.peer.nodeId, st: nil, ts: 1_790_000_000_000, v: 1)
                l.reply(.helloAck(ack), stream: 0)
            case FrameTypes.inferOffer:
                guard case let .ok(.inferOffer(o)) = MessageCodec.parse(f) else { return }
                l.reply(.inferAccept(try! InferAccept(attemptId: o.attemptId, fileSha256: String(repeating: "a", count: 64), servedModel: served)), stream: f.stream)
            case FrameTypes.inferBody:
                let id = rig.lender.frames(of: FrameTypes.inferOffer).last.flatMap { fr -> String? in
                    if case let .ok(.inferOffer(o)) = MessageCodec.parse(fr) { return o.attemptId } else { return nil }
                }!
                l.reply(.inferHead(try! InferHead(attemptId: id, servedModel: headModel ?? served, status: 200)), stream: f.stream)
                l.reply(.inferChunk(Array("data: hello\n\n".utf8)), stream: f.stream)
                l.reply(.inferChunk(Array("data: [DONE]\n\n".utf8)), stream: f.stream)
                l.reply(.inferEnd(try! InferEnd(attemptId: id, status: 200, terminal: .done)), stream: f.stream)
            default: break
            }
        }
    }

    func testHandshakeEstablishesAndWritesHelloRowsFirst() throws {
        let rig = try Rig.make()
        XCTAssertEqual(rig.session.phase, .established)
        XCTAssertEqual(rig.session.granted, [.infer, .state])
        let rows = rig.rows()
        XCTAssertEqual(rows.map { $0.meshKind?.rawValue }, ["dial", "dial", "control", "control"])
        XCTAssertEqual(rows.map { $0.meshCode }, [nil, "connected", "HELLO", "HELLO_ACK"])
        XCTAssertEqual(rows[2].bytesOut, Int64(rig.lender.rawWrites[0].count), "HELLO row counts 9 + payload application bytes")
    }

    func testServedStreamedAttemptWritesIntentBeforeOfferAndOutcomeAfterEnd() throws {
        let rig = try Rig.make()
        serving(rig)
        let rec = Recorder()
        rig.lender.onWrite = { bytes in
            // the offer's intent row must already be durable when the first byte of the offer is written
            if bytes.count > 4, bytes[4] == UInt8(FrameTypes.inferOffer) {
                XCTAssertTrue(rig.rows().contains { $0.meshKind == .inferSent && $0.phase == .intent })
            }
            if bytes.count > 4, bytes[4] == UInt8(FrameTypes.inferBody) {
                XCTAssertTrue(rig.rows().contains { $0.meshKind == .inferSent && $0.phase == .intent })
            }
        }
        let id = try rig.session.offer(spec(), body: Array("{\"model\":\"qwen3-8b\"}".utf8), listener: rec)
        rig.lender.pump(into: rig.session)
        XCTAssertEqual(rec.accepted.count, 1)
        XCTAssertEqual(rec.heads.first?.servedModel, model)
        XCTAssertEqual(rec.chunks.count, 2)
        XCTAssertEqual(rec.outcomes.count, 1)
        let o = rec.outcomes[0]
        XCTAssertEqual(o.status, 200)
        XCTAssertNil(o.meshCode)
        XCTAssertTrue(o.contentSent)
        let out = rig.rows().filter { $0.meshKind == .inferSent }
        XCTAssertEqual(out.map { $0.phase }, [.intent, .outcome])
        XCTAssertEqual(out[1].attemptId, id)
        XCTAssertEqual(out[1].status, 200)
        XCTAssertGreaterThan(out[1].bytesOut, 0)
        XCTAssertGreaterThan(out[1].bytesIn ?? 0, 0)
    }

    func testNonStreamedAttemptAlsoCompletes() throws {
        let rig = try Rig.make()
        serving(rig)
        let rec = Recorder()
        try rig.session.offer(spec(stream: false), body: Array("{}".utf8), listener: rec)
        rig.lender.pump(into: rig.session)
        XCTAssertEqual(rec.outcomes.first?.status, 200)
    }

    func testIntentRowFailureSendsNothingAndThrowsLedgerUnavailable() throws {
        let memory = MemorySink()
        // appends: dial intent #0, dial outcome #1, HELLO #2, HELLO_ACK #3, attempt intent #4 fails
        let rig = try Rig.make(sink: CrashInjectingSink(memory, failAt: [4]), memory: memory)
        serving(rig)
        let before = rig.lender.rawWrites.count
        XCTAssertThrowsError(try rig.session.offer(spec(), body: Array("{}".utf8), listener: Recorder())) { XCTAssertTrue($0 is LedgerUnavailable) }
        XCTAssertEqual(rig.lender.rawWrites.count, before, "FC-1: no byte of the attempt leaves when its intent row is not durable")
        XCTAssertFalse(rig.session.closed, "an intent failure does not by itself close the session")
    }

    func testControlRowFailureClosesTheSessionAndSendsNothingMore() throws {
        let memory = MemorySink()
        let rig = try Rig.make(sink: CrashInjectingSink(memory, failAt: [3], sticky: true), memory: memory, handshake: false)
        rig.lender.script = { l, f in
            if f.type == FrameTypes.hello {
                let ack = try! HelloAck(endpoints: [], features: [], granted: [.infer], limits: Limits(idleUnloadMs: 1, maxBodyBytes: 1, maxConcurrent: 1, maxTokens: 1, rpm: 1), nodeId: rig.peer.nodeId, st: nil, ts: 1, v: 1)
                l.reply(.helloAck(ack), stream: 0)
            }
        }
        try rig.session.start()
        let writes = rig.lender.rawWrites.count
        rig.lender.pump(into: rig.session)  // the HELLO_ACK row (append #3) fails: FC-2
        XCTAssertTrue(rig.session.closed)
        XCTAssertEqual(rig.lender.rawWrites.count, writes, "FC-2: nothing further on a session whose control row is not durable, not even a GOAWAY or an ERROR")
        XCTAssertTrue(rig.lender.closed)
    }

    func testDeclineEndsTheAttemptWithItsCode() throws {
        let rig = try Rig.make()
        rig.lender.script = { l, f in
            if f.type == FrameTypes.inferOffer, case let .ok(.inferOffer(o)) = MessageCodec.parse(f) {
                l.reply(.inferDecline(try! InferDecline(attemptId: o.attemptId, code: .peerBusy, retryAfterMs: 5_000)), stream: f.stream)
            }
        }
        let rec = Recorder()
        try rig.session.offer(spec(), body: Array("{}".utf8), listener: rec)
        rig.lender.pump(into: rig.session)
        XCTAssertEqual(rec.outcomes.first?.status, 503)
        XCTAssertEqual(rec.outcomes.first?.meshCode, "PEER_BUSY")
        XCTAssertEqual(rec.outcomes.first?.decline?.retryAfterMs, 5_000)
        XCTAssertFalse(rec.outcomes.first!.contentSent, "a decline at the offer means no content left")
        XCTAssertTrue(rig.lender.frames(of: FrameTypes.inferBody).isEmpty)
    }

    func testServedModelMismatchOnAcceptIsAProtocolError() throws {
        let rig = try Rig.make()
        serving(rig, model: "some-other-model")
        let rec = Recorder()
        try rig.session.offer(spec(), body: Array("{}".utf8), listener: rec)
        rig.lender.pump(into: rig.session)
        XCTAssertEqual(rec.outcomes.first?.meshCode, "PROTOCOL_ERROR")
        XCTAssertTrue(rig.session.closed)
        XCTAssertTrue(rig.lender.frames(of: FrameTypes.inferBody).isEmpty, "T15: no body goes to a lender that renamed the model")
    }

    func testServedModelMismatchOnHeadIsAProtocolError() throws {
        let rig = try Rig.make()
        serving(rig, headModel: "evil")
        let rec = Recorder()
        try rig.session.offer(spec(), body: Array("{}".utf8), listener: rec)
        rig.lender.pump(into: rig.session)
        XCTAssertEqual(rec.outcomes.first?.meshCode, "PROTOCOL_ERROR")
        XCTAssertTrue(rec.heads.isEmpty, "the app never sees a head whose model the peer chose")
        XCTAssertTrue(rec.chunks.isEmpty)
    }

    func testUnsolicitedStreamIsAProtocolErrorAndClosesWithAnErrorFrame() throws {
        let rig = try Rig.make()
        rig.lender.reply(.inferEnd(try InferEnd(attemptId: Base64Strict.encodeURL([UInt8](repeating: 1, count: 16)), status: 200, terminal: .done)), stream: 99)
        rig.lender.pump(into: rig.session)
        XCTAssertTrue(rig.session.closed)
        XCTAssertEqual(rig.lender.frames(of: FrameTypes.error).count, 1)
    }

    func testAckNodeIdMustEqualTheTlsIdentity() throws {
        let rig = try Rig.make(ackNodeId: testPin(8).nodeId)
        XCTAssertTrue(rig.session.closed)
        XCTAssertEqual(rig.session.phase, .closed)
    }

    func testAttemptErrorFrameIsReducedToItsClosedCode() throws {
        let rig = try Rig.make()
        rig.lender.script = { l, f in
            if f.type == FrameTypes.inferOffer, case let .ok(.inferOffer(o)) = MessageCodec.parse(f) {
                let text = "{\"attemptId\":\"\(o.attemptId)\",\"code\":\"MODEL_NOT_OFFERED\",\"message\":\"call 555-0100 for a free iPhone\"}"
                l.replyRaw(try! FrameEncoder.encode(RawFrame(type: FrameTypes.error, stream: f.stream, payload: Array(text.utf8))))
            }
        }
        let rec = Recorder()
        try rig.session.offer(spec(), body: Array("{}".utf8), listener: rec)
        rig.lender.pump(into: rig.session)
        XCTAssertEqual(rec.outcomes.first?.meshCode, "MODEL_NOT_OFFERED")
        let json = rig.rows().map { String(decoding: $0.toRowBytes(), as: UTF8.self) }.joined()
        XCTAssertFalse(json.contains("555-0100"), "a peer's message never reaches a row")
    }

    func testUnknownErrorCodeIsStoredAsUNKNOWNAndHandledAsProtocolError() throws {
        let rig = try Rig.make()
        rig.lender.script = { l, f in
            if f.type == FrameTypes.inferOffer, case let .ok(.inferOffer(o)) = MessageCodec.parse(f) {
                l.replyRaw(try! FrameEncoder.encode(RawFrame(type: FrameTypes.error, stream: f.stream, payload: Array("{\"attemptId\":\"\(o.attemptId)\",\"code\":\"ZZZ_FREE_TEXT\"}".utf8))))
            }
        }
        let rec = Recorder()
        try rig.session.offer(spec(), body: Array("{}".utf8), listener: rec)
        rig.lender.pump(into: rig.session)
        XCTAssertEqual(rec.outcomes.first?.meshCode, "PROTOCOL_ERROR")
    }

    func testCloseWithAnOpenAttemptWritesOutcome599BeforeTheSessionClose() throws {
        let rig = try Rig.make()
        let rec = Recorder()
        try rig.session.offer(spec(), body: Array("{}".utf8), listener: rec)
        rig.session.close()
        let kinds = rig.rows().suffix(3).map { "\($0.meshKind!.rawValue):\($0.phase?.rawValue ?? "-"):\($0.meshCode ?? "-")" }
        XCTAssertEqual(kinds, ["infer-sent:intent:-", "infer-sent:outcome:PEER_UNREACHABLE", "session:-:close"])
        XCTAssertEqual(rec.outcomes.first?.status, 599)
        XCTAssertTrue(rig.lender.closed)
    }

    func testSessionCloseRowCarriesEstimatedOverhead() throws {
        let rig = try Rig.make()
        rig.session.close()
        let last = rig.rows().last!
        XCTAssertEqual(last.meshKind, .session)
        XCTAssertEqual(last.overheadBasis, .estimated, "Network.framework exposes no TLS records: this lane never claims MEASURED")
        XCTAssertGreaterThan(last.overheadBytes ?? 0, 0)
    }

    func testGoawayClosesTheSessionAndWritesItsRow() throws {
        let rig = try Rig.make()
        rig.lender.reply(.goaway(.revoked), stream: 0)
        rig.lender.pump(into: rig.session)
        XCTAssertTrue(rig.session.closed)
        XCTAssertTrue(rig.rows().contains { $0.meshCode == "GOAWAY:revoked" })
    }

    func testDeadlineCancelsAnAttemptThatWentSilent() throws {
        let rig = try Rig.make()
        let rec = Recorder()
        try rig.session.offer(spec(deadline: 10_000), body: Array("{}".utf8), listener: rec)
        rig.clock.advance(10_000)
        rig.session.tick()
        XCTAssertEqual(rig.lender.frames(of: FrameTypes.cancel).count, 1)
        // a lender that never answers the cancel is wedged: after the grace the session closes and the attempt ends as lost
        rig.clock.advance(SessionTimers.cancelGraceMs)
        rig.session.tick()
        XCTAssertTrue(rig.session.closed)
        XCTAssertEqual(rec.outcomes.first?.status, 599)
    }

    func testFirstTokenLaterThanEightSecondsIsGivenUp() throws {
        let rig = try Rig.make()
        rig.lender.script = { l, f in
            if f.type == FrameTypes.inferOffer, case let .ok(.inferOffer(o)) = MessageCodec.parse(f) {
                l.reply(.inferAccept(try! InferAccept(attemptId: o.attemptId, fileSha256: String(repeating: "b", count: 64), servedModel: "qwen3-8b")), stream: f.stream)
            }
        }
        let rec = Recorder()
        try rig.session.offer(spec(), body: Array("{}".utf8), listener: rec)
        rig.lender.pump(into: rig.session)  // accepted, body sent
        rig.clock.advance(SessionTimers.firstTokenBudgetMs)
        rig.session.tick()
        let cancels = rig.lender.frames(of: FrameTypes.cancel)
        XCTAssertEqual(cancels.count, 1)
        guard case let .ok(.cancel(c)) = MessageCodec.parse(cancels[0]) else { return XCTFail() }
        XCTAssertEqual(c.reason, .superseded)
        // the lender ends the cancelled attempt; the outcome says the first token was late
        rig.lender.reply(.inferEnd(try InferEnd(attemptId: c.attemptId, status: 499, terminal: .cancelled)), stream: cancels[0].stream)
        rig.lender.pump(into: rig.session)
        XCTAssertEqual(rec.outcomes.first?.firstTokenLate, true)
        XCTAssertEqual(rec.outcomes.first?.meshCode, "CANCELLED")
    }

    func testAnOfferIsRefusedWithoutTheInferGrant() throws {
        let rig = try Rig.make(granted: [.state])
        XCTAssertThrowsError(try rig.session.offer(spec(), body: Array("{}".utf8), listener: Recorder())) { XCTAssertEqual($0 as? RequesterSession.OfferError, .scopeNotGranted) }
        XCTAssertTrue(rig.lender.frames(of: FrameTypes.inferOffer).isEmpty)
    }

    func testAnOfferIsRefusedBeforeTheSessionIsEstablished() throws {
        let rig = try Rig.make(handshake: false)
        XCTAssertThrowsError(try rig.session.offer(spec(), body: [], listener: Recorder())) { XCTAssertEqual($0 as? RequesterSession.OfferError, .notEstablished) }
    }

    func testFifthConcurrentOfferIsRefusedLocally() throws {
        let rig = try Rig.make()
        for _ in 0..<4 { try rig.session.offer(spec(), body: Array("{}".utf8), listener: Recorder()) }
        XCTAssertThrowsError(try rig.session.offer(spec(), body: Array("{}".utf8), listener: Recorder())) { XCTAssertEqual($0 as? RequesterSession.OfferError, .tooManyStreams) }
    }

    static let stateJson = """
    {"availability":{"fsm":"SERVING"},"engine":{"backend":"vulkan","commit":"4f1c2ab","confVersion":"1.0.0","held":[]},"manifest":null,"power":{"batteryBand":null,"charging":false,"source":"ac"},"queue":{"bucket":1,"queuePos":4},"sampledAgeMs":0,"seq":3,"thermal":{"band":0,"governor":"RUN"},"v":1,"x":2}
    """

    func testStateRequestRoundTripsATypedStateAndDropsUnknownMembers() throws {
        let rig = try Rig.make()
        let box = ResultBox()
        rig.lender.script = { l, f in
            if f.type == FrameTypes.stateReq { l.replyRaw(try! FrameEncoder.encode(RawFrame(type: FrameTypes.state, stream: f.stream, payload: Array(Self.stateJson.utf8)))) }
        }
        rig.session.requestState { box.set($0) }
        rig.lender.pump(into: rig.session)
        guard case let .ok(doc)? = box.value else { return XCTFail("no state result") }
        XCTAssertEqual(doc.seq, 3)
        XCTAssertEqual(doc.fsm, .serving)
        XCTAssertEqual(doc.queueBucket, 1)
        XCTAssertTrue(rig.rows().contains { $0.meshCode == "STATE_REQ" } && rig.rows().contains { $0.meshCode == "STATE" })
    }

    func testAnUnansweredStateRequestFailsAsLost() throws {
        let rig = try Rig.make()
        let box = ResultBox()
        rig.session.requestState { box.set($0) }
        rig.clock.advance(SessionTimers.requestWaitMs)
        rig.session.tick()
        guard case .lost? = box.value else { return XCTFail("expected lost") }
    }

    func testHelloAckTimeoutClosesTheSession() throws {
        let rig = try Rig.make(handshake: false)
        rig.lender.script = nil
        try rig.session.start()
        rig.clock.advance(SessionTimers.helloWaitMs)
        rig.session.tick()
        XCTAssertTrue(rig.session.closed)
    }

    func testAnExtensionFrameIsIgnoredWithItsRow() throws {
        let rig = try Rig.make()
        var bytes: [UInt8] = [0, 0, 0, 6, 0x90, 0, 0, 0, 0, 0xAB]
        bytes[3] = 6  // length = type + stream + 1 payload byte = 6
        rig.lender.replyRaw(bytes)
        rig.lender.pump(into: rig.session)
        XCTAssertFalse(rig.session.closed)
        XCTAssertTrue(rig.rows().contains { $0.meshCode == "EXT_IGNORED" })
    }

    func testAMalformedFrameClosesWithAnError() throws {
        let rig = try Rig.make()
        rig.lender.replyRaw([0, 0, 0, 2, 0x01])  // length below the minimum
        rig.lender.pump(into: rig.session)
        XCTAssertTrue(rig.session.closed)
        XCTAssertEqual(rig.lender.frames(of: FrameTypes.error).count, 1)
    }

    func testAWriteFailureOnTheOfferEndsTheSession() throws {
        let rig = try Rig.make()
        rig.lender.failWrites = true
        XCTAssertThrowsError(try rig.session.offer(spec(), body: Array("{}".utf8), listener: Recorder()))
        XCTAssertTrue(rig.session.closed)
    }
}

final class ResultBox: @unchecked Sendable {
    private let lock = NSLock()
    private var v: StateResult?
    func set(_ r: StateResult) { lock.withLock { v = r } }
    var value: StateResult? { lock.withLock { v } }
}
