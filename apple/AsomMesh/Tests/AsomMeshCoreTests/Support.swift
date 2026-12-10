import Foundation
@testable import AsomMeshCore

/// A deterministic id source: 16 bytes counted up, as 22-character base64url.
final class IdSource: @unchecked Sendable {
    private let lock = NSLock()
    private var n: UInt8 = 0
    func next() -> String {
        lock.withLock {
            n &+= 1
            return Base64Strict.encodeURL([UInt8](repeating: n, count: 16))
        }
    }
}

/// A fixed pin made from a counter, for tests that need distinct pins without keys.
func testPin(_ n: UInt8) -> Pin { Pin.ofHash([UInt8](repeating: n, count: 32))! }

final class TestClock: @unchecked Sendable {
    private let lock = NSLock()
    private var t: Int64 = 1_790_000_000_000
    func now() -> Int64 { lock.withLock { t } }
    func advance(_ ms: Int64) { lock.withLock { t += ms } }
}

/// The lender's end of an in-memory pipe, written by the session. Frames are decoded with the real decoder (receiver: server) and handed to `script`,
/// whose replies queue in `outbox` until the test pumps them back into the session (no re-entrancy).
final class FakeLender: PeerConnection, @unchecked Sendable {
    let lock = NSLock()
    private(set) var received: [RawFrame] = []
    private(set) var rawWrites: [[UInt8]] = []
    private(set) var closed = false
    private var outbox: [UInt8] = []
    private let decoder = FrameDecoder(receiver: .tlsServer)
    var onWrite: (([UInt8]) -> Void)?
    var script: ((FakeLender, RawFrame) -> Void)?
    var failWrites = false

    struct WriteFailed: Error {}

    func write(_ bytes: [UInt8]) throws {
        if failWrites { throw WriteFailed() }
        onWrite?(bytes)
        var frames: [RawFrame] = []
        lock.withLock {
            rawWrites.append(bytes)
            for ev in decoder.feed(bytes) { if case let .frame(f) = ev { received.append(f); frames.append(f) } }
        }
        for f in frames { script?(self, f) }
    }

    func close() { lock.withLock { closed = true } }

    func reply(_ msg: Message, stream: Int64) {
        let bytes = try! MessageCodec.encode(msg, stream: stream)
        lock.withLock { outbox += bytes }
    }

    func replyRaw(_ bytes: [UInt8]) { lock.withLock { outbox += bytes } }

    /// Hands the queued reply bytes to the session, in one piece, until nothing more is queued.
    func pump(into s: RequesterSession) {
        while true {
            let chunk: [UInt8] = lock.withLock {
                let c = outbox
                outbox = []
                return c
            }
            if chunk.isEmpty { return }
            s.receive(chunk)
        }
    }

    func types() -> [Int] { lock.withLock { received.map(\.type) } }
    func frames(of type: Int) -> [RawFrame] { lock.withLock { received.filter { $0.type == type } } }
}

final class Recorder: AttemptListener, @unchecked Sendable {
    private let lock = NSLock()
    var accepted: [InferAccept] = []
    var heads: [InferHead] = []
    var chunks: [[UInt8]] = []
    var outcomes: [AttemptOutcome] = []
    var acceptAnswer = true
    func onAccepted(_ accept: InferAccept) -> Bool { lock.withLock { accepted.append(accept) }; return acceptAnswer }
    func onHead(_ head: InferHead) { lock.withLock { heads.append(head) } }
    func onChunk(_ bytes: [UInt8]) { lock.withLock { chunks.append(bytes) } }
    func onFinished(_ outcome: AttemptOutcome) { lock.withLock { outcomes.append(outcome) } }
}

struct Rig {
    let session: RequesterSession
    let lender: FakeLender
    let sink: MemorySink
    let clock: TestClock
    let node: NodeLedger
    let peer: Pin
    let sessionId: String

    static func make(sink: RowSink? = nil, memory: MemorySink = MemorySink(), granted: Set<Scope> = [.infer, .state], handshake: Bool = true,
                     ackNodeId: String? = nil) throws -> Rig {
        let clock = TestClock()
        let peer = testPin(7)
        let ids = IdSource()
        let node = NodeLedger(nodeTag: "requesterrequest", sink: sink ?? memory, clock: { clock.now() })
        let lender = FakeLender()
        let sid = Base64Strict.encodeURL([UInt8](repeating: 0xAA, count: 16))
        let me = RequesterIdentity(nodeId: testPin(9).nodeId, name: "Test iPhone", platform: .ios, keyTier: .secureEnclave, sw: "asom-ios/0.0.1")
        // the DIAL rows come first, exactly as the transport writes them
        let out = try node.dial(sessionId: sid, peerNode: peer.nodeTag, destAddr: "192.168.1.40:11436", addrSource: "qr") {
            DialResult(code: "connected", meter: nil, peerPath: .lan)
        }
        let s = RequesterSession(identity: me, peer: peer, peerNodeTag: peer.nodeTag, peerPath: .lan, sessionId: sid, node: node, connection: lender,
                                 handshakeOverhead: out.handshakeOverhead ?? 0, clock: { clock.now() }, ids: { ids.next() })
        let rig = Rig(session: s, lender: lender, sink: memory, clock: clock, node: node, peer: peer, sessionId: sid)
        lender.script = { l, f in
            if f.type == FrameTypes.hello && handshake {
                let ack = try! HelloAck(endpoints: [], features: [], granted: granted, limits: Limits(idleUnloadMs: 300_000, maxBodyBytes: 8_388_608, maxConcurrent: 4, maxTokens: 4096, rpm: 30),
                                        nodeId: ackNodeId ?? peer.nodeId, st: nil, ts: 1_790_000_000_000, v: 1)
                l.reply(.helloAck(ack), stream: 0)
            }
        }
        if handshake {
            try s.start()
            lender.pump(into: s)
        }
        return rig
    }

    func rows() -> [RouteRow] { sink.all() }
}

