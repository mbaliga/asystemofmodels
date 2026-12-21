import XCTest
@testable import AsomMeshCore
@testable import AsomMeshClient

/// A lender that answers by itself: replies are delivered on another queue, as a socket would.
final class LiveLender: PeerConnection, @unchecked Sendable {
    enum Mode { case serve, decline(DeclineWire), dieAfterBody, dieAfterFirstChunk, silentAfterBody }
    let pin: Pin
    let mode: Mode
    let decoder = FrameDecoder(receiver: .tlsServer)
    let lock = NSLock()
    var onReceive: (@Sendable ([UInt8]) -> Void)?
    var onClose: (@Sendable () -> Void)?
    private(set) var offers = 0
    private(set) var bodies: [[UInt8]] = []
    private(set) var attemptId = ""
    private(set) var closedByClient = false
    private var dead = false
    private let q = DispatchQueue(label: "live-lender")

    init(pin: Pin, mode: Mode) { self.pin = pin; self.mode = mode }

    private func reply(_ m: Message, _ stream: Int64) {
        guard let b = try? MessageCodec.encode(m, stream: stream) else { return }
        q.async { [self] in
            if lock.withLock({ dead }) { return }
            onReceive?(b)
        }
    }

    func write(_ bytes: [UInt8]) throws {
        if lock.withLock({ dead }) { throw FakeLender.WriteFailed() }
        for ev in decoder.feed(bytes) {
            guard case let .frame(f) = ev, case let .ok(msg) = MessageCodec.parse(f) else { continue }
            switch msg {
            case .hello:
                let ack = try! HelloAck(endpoints: [], features: [], granted: [.infer, .state], limits: Limits(idleUnloadMs: 300_000, maxBodyBytes: 8_388_608, maxConcurrent: 4, maxTokens: 4096, rpm: 30),
                                        nodeId: pin.nodeId, st: nil, ts: 1_790_000_000_000, v: 1)
                reply(.helloAck(ack), 0)
            case let .inferOffer(o):
                lock.withLock { offers += 1; attemptId = o.attemptId }
                if case let .decline(code) = mode {
                    reply(.inferDecline(try! InferDecline(attemptId: o.attemptId, code: code, retryAfterMs: 5_000)), f.stream)
                } else {
                    reply(.inferAccept(try! InferAccept(attemptId: o.attemptId, fileSha256: String(repeating: "c", count: 64), servedModel: o.model)), f.stream)
                }
            case let .inferBody(b):
                lock.withLock { bodies.append(b) }
                let id = lock.withLock { attemptId }
                switch mode {
                case .serve:
                    reply(.inferHead(try! InferHead(attemptId: id, servedModel: "stories15m", status: 200)), f.stream)
                    reply(.inferChunk(Array("hello ".utf8)), f.stream)
                    reply(.inferChunk(Array("world".utf8)), f.stream)
                    reply(.inferEnd(try! InferEnd(attemptId: id, status: 200, terminal: .done)), f.stream)
                case .dieAfterBody:
                    die()
                case .dieAfterFirstChunk:
                    reply(.inferHead(try! InferHead(attemptId: id, servedModel: "stories15m", status: 200)), f.stream)
                    reply(.inferChunk(Array("partial".utf8)), f.stream)
                    q.asyncAfter(deadline: .now() + 0.05) { [self] in die() }
                case .silentAfterBody, .decline: break
                }
            case .cancel: break
            default: break
            }
        }
    }

    func die() {
        lock.withLock { dead = true }
        onClose?()
    }

    func close() { lock.withLock { closedByClient = true; dead = true } }
}

/// The network: one lender per endpoint.
final class FakeNetwork: PeerDialer, @unchecked Sendable {
    let lock = NSLock()
    var lenders: [String: LiveLender] = [:]
    private(set) var dials: [String] = []
    var dialFailure: DialFailure?
    var pairingPipe: PairingPipe?
    /// A pairing connection that has already closed (and never answers) by the time `dial` returns: the transport's close callback runs before the client has a session.
    var pairingClosedDuringDial = false

    func dial(endpoint: QrEndpoint, expect: ChainMode, policy: AddressPolicy, overlay: Bool, onReceive: @escaping @Sendable ([UInt8]) -> Void, onClose: @escaping @Sendable () -> Void) throws -> DialedConnection {
        lock.withLock { dials.append(endpoint.description) }
        if let f = dialFailure { throw f }
        if case let .expectPairing(p) = expect, pairingClosedDuringDial {
            onClose()
            return DialedConnection(connection: SilentConnection(), presentedPin: p, peerPath: .lan)
        }
        if case .expectPairing = expect, let pipe = pairingPipe {
            pipe.onReceive = onReceive
            return DialedConnection(connection: pipe, presentedPin: pipe.d.pinD, peerPath: .lan)
        }
        guard let l = lock.withLock({ lenders[endpoint.description] }) else { throw DialFailure("refused") }
        switch expect {
        case let .expectPaired(p), let .expectPairing(p): if !p.equalsConstantTime(l.pin) { throw DialFailure("pin-mismatch") }
        default: break
        }
        l.onReceive = onReceive
        l.onClose = onClose
        return DialedConnection(connection: l, presentedPin: l.pin, peerPath: .lan)
    }
}

final class MeshClientTests: XCTestCase {
    final class Flag: @unchecked Sendable {
        private let lock = NSLock()
        private var v: Bool
        init(_ v: Bool) { self.v = v }
        var value: Bool { get { lock.withLock { v } } set { lock.withLock { v = newValue } } }
    }

    struct World {
        let client: MeshClient
        let net: FakeNetwork
        let registry: PeerRegistry
        let sink: MemorySink
        let foreground: Flag
        let lenders: [LiveLender]
    }

    private func world(modes: [LiveLender.Mode], sink: RowSink? = nil, memory: MemorySink = MemorySink()) -> World {
        let net = FakeNetwork()
        let registry = PeerRegistry(InMemoryPeerStore())
        let book = EndpointBook()
        let clock = TestClock()
        let node = NodeLedger(nodeTag: "requesterrequest", sink: sink ?? memory, clock: { clock.now() })
        let ids = IdSource()
        var lenders: [LiveLender] = []
        var order = ProviderOrder()
        for (i, m) in modes.enumerated() {
            let pin = testPin(UInt8(0x20 + i))
            let l = LiveLender(pin: pin, mode: m)
            lenders.append(l)
            let ep = Endpoints.parse("192.168.1.\(40 + i):11436")!
            net.lenders[ep.description] = l
            let c = PairingCeremony(pin: pin, label: "Lender \(i)", platform: "linux", clazz: .own, transcript: [UInt8](repeating: 9, count: 32), grantedInbound: [])
            c.localApprove(); c.remoteApprove()
            _ = registry.commitPairing(c, nowMs: 1)
            _ = registry.setRoute(pin, enabled: true, ceiling: .d1)
            book.add(pin, endpoint: ep, source: .qr)
            order.add(pin)
        }
        let fg = Flag(true)
        let me = RequesterIdentity(nodeId: testPin(9).nodeId, name: "Test iPhone", platform: .ios, keyTier: .secureEnclave, sw: "asom-ios/0.0.1")
        let client = MeshClient(config: .init(identity: me, appPairingId: "app-1", localAliasKey: [UInt8](repeating: 3, count: 32)), registry: registry, endpoints: book, node: node, dialer: net,
                                order: order, foreground: { fg.value }, clock: { clock.now() }, random: { n in (0..<n).map { _ in UInt8.random(in: 0...255) } })
        return World(client: client, net: net, registry: registry, sink: memory, foreground: fg, lenders: lenders)
    }

    private func request(_ extra: String = "") -> ChatRequest {
        ChatRequest(callerPkg: "xyz.mdhv.asom.ios", requestId: "r1", model: "stories15m", body: Array("{\"model\":\"stories15m\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]\(extra)}".utf8), stream: true, deadlineMs: 60_000)
    }

    private func collect(_ s: AsyncThrowingStream<ChatEvent, Error>) async -> (events: [ChatEvent], error: Error?) {
        var out: [ChatEvent] = []
        do { for try await e in s { out.append(e) } } catch { return (out, error) }
        return (out, nil)
    }

    func testAServedChatStreamsHeadChunksAndDone() async throws {
        let w = world(modes: [.serve])
        let r = await collect(w.client.chat(request()))
        XCTAssertNil(r.error)
        guard case let .done(res)? = r.events.last else { return XCTFail("\(r.events)") }
        XCTAssertEqual(res.egress, "peer")
        XCTAssertEqual(res.servedBy, "peer:\(w.client.alias(of: w.lenders[0].pin))/stories15m", "the model in the header is the id this requester offered")
        XCTAssertNil(res.failover)
        let body = r.events.compactMap { if case let .chunk(b) = $0 { return b } else { return nil } }.flatMap { $0 }
        XCTAssertEqual(String(decoding: body, as: UTF8.self), "hello world")
        XCTAssertEqual(w.lenders[0].offers, 1)
        XCTAssertTrue(w.sink.all().contains { $0.meshKind == .dial && $0.phase == .intent }, "the DIAL intent row exists")
    }

    func testTheAliasIsStablePerAppAndNeverThePin() {
        let w = world(modes: [.serve])
        let a = w.client.alias(of: w.lenders[0].pin)
        XCTAssertEqual(a, w.client.alias(of: w.lenders[0].pin))
        XCTAssertEqual(a.count, 16)
        XCTAssertNotEqual(a, w.lenders[0].pin.nodeTag)
    }

    func testADeclineFailsOverToTheNextProviderAndSaysSo() async {
        let w = world(modes: [.decline(.peerBusy), .serve])
        let r = await collect(w.client.chat(request()))
        guard case let .done(res)? = r.events.last else { return XCTFail("\(r.events) \(String(describing: r.error))") }
        XCTAssertEqual(res.failover, "peer-unavailable")
        XCTAssertEqual(res.attemptIds.count, 2)
        XCTAssertEqual(w.lenders[1].offers, 1)
        XCTAssertTrue(w.client.providers()[0].coolingDown, "the declining peer is cooling down for its retryAfter")
    }

    func testAPeerLostAfterTheBodyFailsOverAsPeerLost() async {
        let w = world(modes: [.dieAfterBody, .serve])
        let r = await collect(w.client.chat(request()))
        guard case let .done(res)? = r.events.last else { return XCTFail("\(r.events) \(String(describing: r.error))") }
        XCTAssertEqual(res.failover, "peer-lost")
        let rows = w.sink.all().filter { $0.meshKind == .inferSent && $0.phase == .outcome }
        XCTAssertEqual(rows.map { $0.status }, [599, 200])
        XCTAssertEqual(rows.first?.meshCode, "PEER_UNREACHABLE")
    }

    func testAStreamThatBreaksAfterDeliveredBytesIsInterruptedNotSpliced() async {
        let w = world(modes: [.dieAfterFirstChunk, .serve])
        let r = await collect(w.client.chat(request()))
        XCTAssertEqual(r.error as? MeshClientError, .streamInterrupted)
        XCTAssertEqual(w.lenders[1].offers, 0, "no second peer ever sees a request whose answer had begun")
        XCTAssertFalse(r.events.contains { if case .done = $0 { return true } else { return false } })
    }

    func testAtMostThreePeerAttemptsEvenWithMoreProviders() async {
        let w = world(modes: [.decline(.peerBusy), .decline(.peerBusy), .decline(.peerBusy), .decline(.peerBusy), .serve])
        let r = await collect(w.client.chat(request()))
        guard case .providersFailed? = r.error as? MeshClientError else { return XCTFail("\(String(describing: r.error))") }
        XCTAssertEqual(w.lenders.map(\.offers), [1, 1, 1, 0, 0])
    }

    func testTheIntentRowFailureStopsEverythingWithLedgerUnavailable() async {
        let memory = MemorySink()
        // appends: dial intent #0, dial outcome #1, HELLO #2, HELLO_ACK #3, attempt intent #4 fails
        let w = world(modes: [.serve, .serve], sink: CrashInjectingSink(memory, failAt: [4]), memory: memory)
        let r = await collect(w.client.chat(request()))
        XCTAssertEqual(r.error as? MeshClientError, .ledgerUnavailable)
        XCTAssertEqual(w.lenders[0].offers, 0, "FC-1: no byte of the attempt left")
        XCTAssertEqual(w.lenders[1].offers, 0, "and no further candidate is tried")
    }

    func testAManualEndpointPassesTheSameDestinationTestAsEveryOtherSource() {
        let w = world(modes: [.serve])
        let pin = w.lenders[0].pin
        XCTAssertTrue(w.client.addEndpoint(pin, hostPort: "10.1.2.3:11436"))
        XCTAssertTrue(w.client.addEndpoint(pin, hostPort: " 192.168.7.7:11436 "), "surrounding spaces are trimmed")
        XCTAssertFalse(w.client.addEndpoint(pin, hostPort: "8.8.8.8:11436"), "a public address is refused")
        XCTAssertFalse(w.client.addEndpoint(pin, hostPort: "0.0.0.0:11436"), "a wildcard is refused")
        XCTAssertFalse(w.client.addEndpoint(pin, hostPort: "lender.example.com:11436"), "a DNS name is refused")
        XCTAssertFalse(w.client.addEndpoint(pin, hostPort: "127.0.0.1:11436"), "production has no loopback")
        XCTAssertFalse(w.client.addEndpoint(pin, hostPort: "not an endpoint"))
        let list = w.client.endpointList(pin)
        XCTAssertTrue(list.contains { $0.endpoint == "10.1.2.3:11436" && $0.source == "user" })
        XCTAssertFalse(list.contains { $0.endpoint.hasPrefix("8.8.8.8") })
    }

    func testTheBorrowSwitchRemovesAPeerFromTheCandidates() async {
        let w = world(modes: [.serve, .serve])
        _ = w.client.setRouting(w.lenders[0].pin, enabled: false)
        XCTAssertFalse(w.client.providers()[0].routeEnabled)
        let r = await collect(w.client.chat(request()))
        guard case .done? = r.events.last else { return XCTFail("\(r.events) \(String(describing: r.error))") }
        XCTAssertEqual(w.lenders[0].offers, 0)
        XCTAssertEqual(w.lenders[1].offers, 1)
        _ = w.client.setRouting(w.lenders[1].pin, enabled: false)
        let r2 = await collect(w.client.chat(request()))
        XCTAssertEqual(r2.error as? MeshClientError, .noProvider)
    }

    func testBackgroundNeverDials() async {
        let w = world(modes: [.serve])
        w.foreground.value = false
        let r = await collect(w.client.chat(request()))
        XCTAssertEqual(r.error as? MeshClientError, .notForeground)
        XCTAssertTrue(w.net.dials.isEmpty)
        XCTAssertTrue(w.sink.all().isEmpty, "no DIAL row, no byte: quiescence")
        do {
            _ = try await w.client.pair(uri: "asom-pair:1?k=x")
            XCTFail()
        } catch { XCTAssertEqual(error as? MeshClientError, .notForeground) }
    }

    func testARevokedPeerIsNeverDialledAgain() async {
        let w = world(modes: [.serve])
        _ = await collect(w.client.chat(request()))
        XCTAssertEqual(w.client.openSessionCount(), 1)
        _ = w.client.revoke(w.lenders[0].pin)
        XCTAssertEqual(w.client.openSessionCount(), 0, "revoke closes the open session")
        let dialsBefore = w.net.dials.count
        let r = await collect(w.client.chat(request()))
        XCTAssertEqual(r.error as? MeshClientError, .noProvider)
        XCTAssertEqual(w.net.dials.count, dialsBefore)
        XCTAssertEqual(w.registry.statusLookup(w.lenders[0].pin), .known(.revoked))
    }

    func testTheNormaliserRunsBeforeTheBodyLeaves() async {
        let w = world(modes: [.serve])
        let r = await collect(w.client.chat(request(#","user":"u-42","metadata":{"k":1}"#)))
        guard case let .done(res)? = r.events.last else { return XCTFail("\(String(describing: r.error))") }
        XCTAssertEqual(res.droppedFields, ["user", "metadata"])
        let sent = String(decoding: w.lenders[0].bodies[0], as: UTF8.self)
        XCTAssertFalse(sent.contains("u-42"))
        XCTAssertFalse(sent.contains("metadata"))
        let row = w.sink.all().last { $0.meshKind == .inferSent && $0.phase == .outcome }
        XCTAssertNotNil(row)
    }

    func testABodyThatNeedsToolsHasNoEligibleProvider() async {
        let w = world(modes: [.serve])
        let r = await collect(w.client.chat(request(#","tools":[]"#)))
        XCTAssertEqual(r.error as? MeshClientError, .noProvider)
        XCTAssertEqual(w.lenders[0].offers, 0)
    }

    func testMeshOffMeansNoCandidatesAndNoDial() async {
        let net = FakeNetwork()
        let registry = PeerRegistry(InMemoryPeerStore())
        let clock = TestClock()
        let node = NodeLedger(nodeTag: "x", sink: MemorySink(), clock: { clock.now() })
        let me = RequesterIdentity(nodeId: testPin(9).nodeId, name: "n", platform: .ios, keyTier: .file, sw: "asom-ios/0.0.1")
        let client = MeshClient(config: .init(identity: me, appPairingId: "a", localAliasKey: [1]), registry: registry, endpoints: EndpointBook(), node: node, dialer: net,
                                foreground: { true }, meshEnabled: { false }, clock: { clock.now() }, random: { n in [UInt8](repeating: 1, count: n) })
        let r = await collect(client.chat(request()))
        XCTAssertEqual(r.error as? MeshClientError, .noProvider)
        XCTAssertTrue(net.dials.isEmpty)
    }

    func testAQrWithALoopbackAddressIsRefusedBeforeAnyDial() async {
        let w = world(modes: [])
        let uri = "asom-pair:1?k=\(testPin(1).nodeId)&a=127.0.0.1:11436&s=\(Base64Strict.encodeURL([UInt8](repeating: 1, count: 32)))&x=1790000120&n=Dell"
        do {
            _ = try await w.client.pair(uri: uri)
            XCTFail("accepted")
        } catch { XCTAssertEqual(error as? MeshClientError, .qr(.addressNotEligible)) }
        XCTAssertTrue(w.net.dials.isEmpty)
    }

    func testAFailedDialWritesItsOutcomeRowAndReportsTheCode() async {
        let w = world(modes: [.serve])
        w.net.dialFailure = DialFailure("timeout")
        let r = await collect(w.client.chat(request()))
        XCTAssertNotNil(r.error)
        let dial = w.sink.all().filter { $0.meshKind == .dial }
        XCTAssertEqual(dial.map { $0.phase }, [.intent, .outcome])
        XCTAssertEqual(dial.last?.meshCode, "timeout")
        XCTAssertEqual(dial.last?.status, 599)
    }

    /// A close that arrives while the dial is still returning (before the client has built its session) must end the ceremony, not vanish: before the fix `pair` never returned.
    func testAPairingConnectionThatClosesBeforeTheSessionExistsFailsAsConnectionLost() async throws {
        let net = FakeNetwork()
        net.pairingClosedDuringDial = true
        let pinD = testPin(0xD1)
        let me = RequesterIdentity(nodeId: testPin(0x51).nodeId, name: "Test iPhone", platform: .ios, keyTier: .secureEnclave, sw: "asom-ios/0.0.1")
        let clock = TestClock()
        let client = MeshClient(config: .init(identity: me, appPairingId: "a", localAliasKey: [1]), registry: PeerRegistry(InMemoryPeerStore()), endpoints: EndpointBook(),
                                node: NodeLedger(nodeTag: "x", sink: MemorySink(), clock: { clock.now() }), dialer: net, foreground: { true }, clock: { clock.now() },
                                random: { n in [UInt8](repeating: 0xA5, count: n) })
        let payload = QrPayload(pinD: pinD, endpoints: [Endpoints.parse("192.168.1.40:11436")!], secret: [UInt8](repeating: 0x42, count: 32), expirySec: 1_790_000_120, name: "Dell tower")
        let outcome: Result<PairingTicket, Error> = await withTaskGroup(of: Result<PairingTicket, Error>?.self) { g in
            g.addTask { do { return .success(try await client.pair(uri: QrUri.encode(payload))) } catch { return .failure(error) } }
            g.addTask { try? await Task.sleep(nanoseconds: 3_000_000_000); return nil }
            let first = await g.next()!
            g.cancelAll()
            return first ?? .failure(MeshClientError.dialFailed("pair never returned"))
        }
        guard case let .failure(e) = outcome else { return XCTFail("a pairing on a closed connection produced a ticket") }
        XCTAssertEqual(e as? MeshClientError, .pairingFailed(.connectionLost))
    }

    func testPairingEndToEndThroughTheClient() async throws {
        let net = FakeNetwork()
        let pinD = testPin(0xD1)
        let secret = [UInt8](repeating: 0x42, count: 32)
        let me = RequesterIdentity(nodeId: testPin(0x51).nodeId, name: "Test iPhone", platform: .ios, keyTier: .secureEnclave, sw: "asom-ios/0.0.1")
        let d = PairingSessionTests.FakeD(pinD: pinD, secret: secret)
        d.pinS = me.pinValueForTests
        let live = PairingPipe(d)
        net.pairingPipe = live
        let registry = PeerRegistry(InMemoryPeerStore())
        let clock = TestClock()
        let node = NodeLedger(nodeTag: "x", sink: MemorySink(), clock: { clock.now() })
        let client = MeshClient(config: .init(identity: me, appPairingId: "a", localAliasKey: [1]), registry: registry, endpoints: EndpointBook(), node: node, dialer: net,
                                foreground: { true }, clock: { clock.now() }, random: { n in [UInt8](repeating: 0xA5, count: n) })
        let payload = QrPayload(pinD: pinD, endpoints: [Endpoints.parse("192.168.1.40:11436")!], secret: secret, expirySec: 1_790_000_120, name: "Dell tower")
        let ticket = try await client.pair(uri: QrUri.encode(payload))
        XCTAssertEqual(ticket.sas, PairCrypto.sas(pinD: pinD, pinS: me.pinValueForTests, nonceS: [UInt8](repeating: 0xA5, count: 32), nonceD: d.nonceD))
        XCTAssertEqual(registry.statusLookup(pinD), .absent)
        d.typedCode = ticket.sas
        ticket.approve()
        let result = await ticket.result()
        XCTAssertEqual(try result.get().nodeId, pinD.nodeId)
        XCTAssertEqual(registry.statusLookup(pinD), .known(.paired))
        let list = client.providers()
        XCTAssertEqual(list.count, 1)
        XCTAssertTrue(list[0].routeEnabled)
        XCTAssertEqual(list[0].name, "Dell tower (self-reported)")
    }
}

extension RequesterIdentity { var pinValueForTests: Pin { Pin.fromNodeId(nodeId)! } }

/// A connection that takes every write and never answers.
final class SilentConnection: PeerConnection, @unchecked Sendable {
    func write(_ bytes: [UInt8]) throws {}
    func close() {}
}

/// A pairing-mode pipe in front of a FakeD: bytes written by the client go to D, D's replies come back on another queue.
final class PairingPipe: PeerConnection, @unchecked Sendable {
    let d: PairingSessionTests.FakeD
    var onReceive: (@Sendable ([UInt8]) -> Void)?
    private let q = DispatchQueue(label: "pairing-pipe")
    init(_ d: PairingSessionTests.FakeD) { self.d = d }
    func write(_ bytes: [UInt8]) throws {
        try d.write(bytes)
        let out = d.outbox
        d.outbox = []
        if !out.isEmpty { q.async { [self] in onReceive?(out) } }
    }
    func close() {}
}

