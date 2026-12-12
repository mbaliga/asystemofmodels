import XCTest
@testable import AsomMeshCore

/// The pairing ceremony as S, against a test-side D written from trust.md 4.5/4.6 using only PairCrypto and the codec.
final class PairingSessionTests: XCTestCase {
    final class Events: @unchecked Sendable {
        private let lock = NSLock()
        private var list: [PairingUiEvent] = []
        func add(_ e: PairingUiEvent) { lock.withLock { list.append(e) } }
        var all: [PairingUiEvent] { lock.withLock { list } }
    }

    /// D: opens a window, checks the proof, draws nonce_D, shows nothing (R3), and approves only a code typed correctly from S's screen.
    final class FakeD: PeerConnection, @unchecked Sendable {
        let pinD: Pin, secret: [UInt8], nonceD: [UInt8]
        let decoder = FrameDecoder(receiver: .tlsServer, mode: .pairing)
        var commitment: [UInt8] = [], pinS: Pin?, revealed: [UInt8]?
        var typedCode: String?
        var outbox: [UInt8] = []
        var sawProofValid = false
        var sentTranscript: [UInt8]?
        var corruptTranscript = false
        var extraCommitMember = false
        var ack: [UInt8]?
        var closed = false
        var received: [Int] = []

        init(pinD: Pin, secret: [UInt8]) {
            self.pinD = pinD; self.secret = secret; nonceD = [UInt8](repeating: 0x5A, count: 32)
        }

        func queue(_ type: Int, _ payload: [UInt8]) { outbox += try! FrameEncoder.encode(RawFrame(type: type, stream: 1, payload: payload)) }

        func write(_ bytes: [UInt8]) throws {
            for ev in decoder.feed(bytes) {
                guard case let .frame(f) = ev else { continue }
                received.append(f.type)
                switch f.type {
                case FrameTypes.pairHello:
                    guard case let .ok(h) = PairMessages.parseHello(f.payload), let s = pinS else { return }
                    commitment = h.nonceS
                    sawProofValid = PairCrypto.proofValid(secret: secret, pinD: pinD, pinS: s, nonceS: h.nonceS, presented: h.proof)
                    queue(FrameTypes.pairChallenge, PairMessages.encodeChallenge(PairChallenge(nonceD: nonceD, name: "Dell tower", platform: "linux", keyTier: "file")))
                case FrameTypes.pairDecision:
                    guard case let .ok(d) = PairMessages.parseDecision(f.payload), let s = pinS else { return }
                    guard d.approve, let reveal = d.reveal, PairCrypto.commitmentOpens(commitment: commitment, revealed: reveal) else {
                        queue(FrameTypes.pairDecision, PairMessages.encodeDecision(PairDecision(approve: false)))
                        return
                    }
                    revealed = reveal
                    let sas = PairCrypto.sas(pinD: pinD, pinS: s, nonceS: reveal, nonceD: nonceD)
                    guard let typed = typedCode, PairCrypto.typedCodeMatches(sas: sas, typed: typed) else {
                        queue(FrameTypes.pairDecision, PairMessages.encodeDecision(PairDecision(approve: false)))
                        return
                    }
                    queue(FrameTypes.pairDecision, PairMessages.encodeDecision(PairDecision(approve: true)))
                    var t = PairCrypto.transcript(pinD: pinD, pinS: s, nonceS: reveal, nonceD: nonceD)
                    if corruptTranscript { t[0] ^= 0xFF }
                    sentTranscript = t
                    var payload = PairMessages.encodeCommit(PairCommit(transcript: t))
                    if extraCommitMember {
                        // a received locSeed is dropped like any unknown member (R3: there is no locSeed in S3)
                        payload = Array("{\"locSeed\":\"AAAA\",\"transcript\":\"\(Base64Strict.encodeURL(t))\",\"v\":1}".utf8)
                    }
                    queue(FrameTypes.pairCommit, payload)
                case FrameTypes.pairCommitAck:
                    if case let .ok(a) = PairMessages.parseCommitAck(f.payload) { ack = a.transcript }
                default: break
                }
            }
        }

        func close() { closed = true }
        func pump(into s: PairingSession) {
            while !outbox.isEmpty {
                let b = outbox
                outbox = []
                s.receive(b)
            }
        }
    }

    struct Setup {
        let session: PairingSession
        let d: FakeD
        let events: Events
        let registry: PeerRegistry
        let sink: MemorySink
        let own: Pin
        let nonceS: [UInt8]
    }

    private func setup(sink: RowSink? = nil, memory: MemorySink = MemorySink(), store: PeerStore = InMemoryPeerStore()) -> Setup {
        let pinD = testPin(0xD1), own = testPin(0x51)
        let secret = [UInt8](repeating: 0x42, count: 32)
        let payload = QrPayload(pinD: pinD, endpoints: [Endpoints.parse("192.168.1.40:11436")!], secret: secret, expirySec: 1_790_000_120, name: "Dell tower")
        let clock = TestClock()
        let node = NodeLedger(nodeTag: "requesterrequest", sink: sink ?? memory, clock: { clock.now() })
        let d = FakeD(pinD: pinD, secret: secret)
        d.pinS = own
        let events = Events()
        let registry = PeerRegistry(store)
        let sid = Base64Strict.encodeURL([UInt8](repeating: 0xBB, count: 16))
        let out = try! node.dial(sessionId: sid, peerNode: pinD.nodeTag, destAddr: "192.168.1.40:11436", addrSource: "qr") { DialResult(code: "connected", peerPath: .lan) }
        let s = PairingSession(payload: payload, ownPin: own, ownName: "Test iPhone", platform: .ios, keyTier: .secureEnclave, registry: registry, node: node, sessionId: sid, peerPath: .lan,
                               connection: d, handshakeOverhead: out.handshakeOverhead ?? 0, clock: { clock.now() }, onEvent: { events.add($0) })
        return Setup(session: s, d: d, events: events, registry: registry, sink: memory, own: own, nonceS: [UInt8](repeating: 0xA5, count: 32))
    }

    private func sasOf(_ e: Events) -> String? { e.all.compactMap { if case let .sas(s) = $0 { return s } else { return nil } }.first }

    func testHappyPathWritesTheRegistryRowOnlyAfterBothApprovalsAndAcksWithTheTranscript() throws {
        let t = setup()
        t.session.start(presentedPin: t.d.pinD, freshNonceS: t.nonceS)
        t.d.pump(into: t.session)
        XCTAssertTrue(t.d.sawProofValid, "the proof binds the commitment, the QR secret and both pins")
        XCTAssertNotEqual(t.d.commitment, t.nonceS, "R3: PAIR_HELLO carries the commitment, not the nonce")
        XCTAssertEqual(t.d.commitment, PairCrypto.commitNonce(t.nonceS))
        let sas = try XCTUnwrap(sasOf(t.events))
        XCTAssertEqual(sas, PairCrypto.sas(pinD: t.d.pinD, pinS: t.own, nonceS: t.nonceS, nonceD: t.d.nonceD))
        XCTAssertEqual(t.registry.statusLookup(t.d.pinD), .absent, "nothing is trusted before the person approved")
        t.d.typedCode = sas  // the person types S's code on D
        t.session.approve()
        t.d.pump(into: t.session)
        XCTAssertEqual(t.registry.statusLookup(t.d.pinD), .known(.paired))
        XCTAssertEqual(t.d.ack, t.d.sentTranscript, "S acknowledges with the transcript it computed itself")
        XCTAssertEqual(t.events.all.last, .paired(t.d.pinD))
        let row = try XCTUnwrap(t.registry.row(t.d.pinD))
        XCTAssertEqual(row.routeEnabled, 0, "routing to a new peer is a separate, explicit act")
        XCTAssertEqual(row.inboundScopesJson, "[]", "S grants D nothing: this lane never serves")
        XCTAssertEqual(row.pairTranscript, t.d.sentTranscript)
        XCTAssertTrue(t.sink.all().contains { $0.meshKind == .pairing && $0.meshCode == "PAIR_COMMIT_ACK" })
    }

    func testAWrongCodeIsRefusedAndNothingIsStored() throws {
        let t = setup()
        t.session.start(presentedPin: t.d.pinD, freshNonceS: t.nonceS)
        t.d.pump(into: t.session)
        t.d.typedCode = "000 000"  // not the code on S's screen
        t.session.approve()
        t.d.pump(into: t.session)
        XCTAssertEqual(t.registry.statusLookup(t.d.pinD), .absent)
        XCTAssertEqual(t.events.all.last, .failed(.declinedRemote))
        XCTAssertNil(t.d.ack)
        XCTAssertTrue(t.d.closed)
    }

    func testAMismatchedTranscriptInCommitWritesNoRow() throws {
        let t = setup()
        t.d.corruptTranscript = true
        t.session.start(presentedPin: t.d.pinD, freshNonceS: t.nonceS)
        t.d.pump(into: t.session)
        t.d.typedCode = sasOf(t.events)
        t.session.approve()
        t.d.pump(into: t.session)
        XCTAssertEqual(t.registry.statusLookup(t.d.pinD), .absent)
        XCTAssertEqual(t.events.all.last, .failed(.transcriptMismatch))
        XCTAssertNil(t.d.ack)
    }

    func testALocSeedInPairCommitIsIgnored() throws {
        let t = setup()
        t.d.extraCommitMember = true
        t.session.start(presentedPin: t.d.pinD, freshNonceS: t.nonceS)
        t.d.pump(into: t.session)
        t.d.typedCode = sasOf(t.events)
        t.session.approve()
        t.d.pump(into: t.session)
        XCTAssertEqual(t.registry.statusLookup(t.d.pinD), .known(.paired))
    }

    func testRegistryWriteFailureSendsNoAcknowledgement() throws {
        let store = InMemoryPeerStore()
        let t = setup(store: store)
        t.session.start(presentedPin: t.d.pinD, freshNonceS: t.nonceS)
        t.d.pump(into: t.session)
        t.d.typedCode = sasOf(t.events)
        store.failWrites = true
        t.session.approve()
        t.d.pump(into: t.session)
        XCTAssertNil(t.d.ack)
        XCTAssertEqual(t.events.all.last, .failed(.writeFailed))
    }

    func testTheNonceIsOpenedOnlyWithS_OwnApproval() throws {
        let t = setup()
        t.session.start(presentedPin: t.d.pinD, freshNonceS: t.nonceS)
        t.d.pump(into: t.session)
        XCTAssertNil(t.d.revealed)
        t.session.decline()
        t.d.pump(into: t.session)
        XCTAssertNil(t.d.revealed, "a decline never carries an opening")
        XCTAssertEqual(t.events.all.last, .failed(.declinedLocal))
    }

    func testACommitBeforeBothApprovalsIsAProtocolError() throws {
        let t = setup()
        t.session.start(presentedPin: t.d.pinD, freshNonceS: t.nonceS)
        t.d.pump(into: t.session)
        t.d.queue(FrameTypes.pairCommit, PairMessages.encodeCommit(PairCommit(transcript: [UInt8](repeating: 1, count: 32))))
        t.d.pump(into: t.session)
        XCTAssertEqual(t.registry.statusLookup(t.d.pinD), .absent)
        XCTAssertEqual(t.events.all.last, .failed(.protocolViolation))
    }

    func testAnUnexpectedFrameTypeInPairingModeEndsTheCeremony() throws {
        let t = setup()
        t.session.start(presentedPin: t.d.pinD, freshNonceS: t.nonceS)
        t.d.pump(into: t.session)
        t.session.receive(try MessageCodec.encode(.goaway(.idle), stream: 0))  // not a PAIR_* frame: the decoder refuses it in pairing mode
        XCTAssertEqual(t.events.all.last, .failed(.protocolViolation))
    }

    func testAPairingRowThatIsNotDurableSendsNothing() throws {
        let memory = MemorySink()
        // appends: dial intent #0, dial outcome #1, PAIR_HELLO #2 fails
        let t = setup(sink: CrashInjectingSink(memory, failAt: [2]), memory: memory)
        t.session.start(presentedPin: t.d.pinD, freshNonceS: t.nonceS)
        XCTAssertTrue(t.d.received.isEmpty, "FC-2: the frame leaves only after its row is durable")
        XCTAssertEqual(t.events.all.last, .failed(.writeFailed))
    }

    func testTheRequesterWritesSessionCloseWithEstimatedOverhead() throws {
        let t = setup()
        t.session.start(presentedPin: t.d.pinD, freshNonceS: t.nonceS)
        t.d.pump(into: t.session)
        t.session.cancel()
        let last = t.sink.all().last!
        XCTAssertEqual(last.meshKind, .session)
        XCTAssertEqual(last.overheadBasis, .estimated)
    }
}
