// L02, REQUESTER ROWS ONLY: which frame or event produces which ledger rows (LAB_SPEC 7.6), driven through this lane's dialer-side classes
// (`NodeLedger.dial`, `SessionLedger`, `RequesterAttempt`) over a stub wire. The lab's expected value holds both nodes ("A" the dialer, "B" the lender);
// only the "A" member is compared. The lender's rows ("B") are not produced here: this lane never lends.
// Not run (NOT IMPLEMENTED, listed in ci/not-implemented.txt): vectors that need node B's own behaviour for A's rows (a failure injected on B, the
// listener's inbound-refused counter) and the request-level terminal rows (the router's, s3-apple-app).
// Overhead is not shown in the rows this family compares (only its basis): the stub wire reports `measured` or `estimated` as the vector asks.
import AsomMeshCore
import Foundation

private final class SimMeter: TransportMeter, @unchecked Sendable {
    let basis: OverheadBasis
    private let lock = NSLock()
    private var plain: Int64 = 0, network: Int64 = 0
    init(basis: OverheadBasis) { self.basis = basis }
    func note(_ app: Int64) { lock.withLock { plain += app; network += app + 22 * ((app + 16383) / 16384) } }
    func networkBytes() -> Int64 { lock.withLock { network + 3000 } }
    func plaintextBytes() -> Int64 { lock.withLock { plain } }
    func handshakeNetworkBytes() -> Int64 { 3000 }
}

private final class SimWire: WireOut, @unchecked Sendable {
    let simMeter: SimMeter?
    var meter: TransportMeter? { simMeter }
    init(meter: SimMeter?) { simMeter = meter }
    func send(_ frame: LedgerFrame) throws { simMeter?.note(frame.appBytes) }
    func close() {}
}

private struct SplitMix {
    var state: UInt64
    mutating func next() -> UInt64 {
        state &+= 0x9E37_79B9_7F4A_7C15
        var z = state
        z = (z ^ (z >> 30)) &* 0xBF58_476D_1CE4_E5B9
        z = (z ^ (z >> 27)) &* 0x94D0_49BB_1331_11EB
        return z ^ (z >> 31)
    }
    mutating func b64u(_ n: Int) -> String { Base64Strict.encodeURL((0..<n).map { _ in UInt8(truncatingIfNeeded: next()) }) }
}

public struct L02: Family {
    public init() {}
    public let name = "L02"
    public let files = ["ledger/L02-frame-rows.json"]

    public func project(_ expected: JValue) -> JValue {
        guard let a = expected.member("A") else { return expected }
        return jo([("A", a)])
    }

    public func observe(_ v: Vector) throws -> Observed {
        let i = v.input
        var failNode: String?
        var sink: RowSink = MemorySink()
        let memory = MemorySink()
        sink = memory
        if let f = i.member("fail") {
            failNode = try f.str("node")
            if failNode == "B" { throw NotImplemented("a failure injected on the lender (node B) changes what B sends to A: the lender sim is not ported") }
            let mode: CrashInjectingSink.Mode = (f.strOrNil("mode") ?? "BEFORE_WRITE") == "AFTER_WRITE" ? .afterWrite : .beforeWrite
            sink = CrashInjectingSink(memory, failAt: [Int(try f.int("at"))], mode: mode, sticky: (try? f.bool("sticky")) ?? false)
        }
        let measured = (i.member("measured").flatMap { v -> Bool? in if case let .bool(b) = v { return b } else { return nil } }) ?? true
        var rng = SplitMix(state: UInt64(try i.int("seed")))
        var tickMs: Int64 = 1_790_000_000_000
        let ledger = NodeLedger(nodeTag: "aaaaaaaaaaaaaaaa", sink: sink, clock: { 0 })
        _ = tickMs
        tickMs += 1
        let peerTag = String((0..<16).map { _ in Array("abcdefghijklmnopqrstuvwxyz234567")[Int(rng.next() % 32)] })

        var sess: SessionLedger?
        var attempts: [String: RequesterAttempt] = [:]
        var attemptCount: [String: Int] = [:]
        do {
            for step in try i.arr("steps") {
                switch try step.str("op") {
                case "dial":
                    let mode: SessionMode = step.strOrNil("mode") == "pairing" ? .pairing : .established
                    let outcome = step.strOrNil("outcome") ?? "connected"
                    let source = step.strOrNil("source") ?? "qr"
                    let iface = IfaceKind(rawValue: (step.strOrNil("iface") ?? "wifi").lowercased()) ?? .other
                    let sid = rng.b64u(16)
                    let expected = PeerPathRule.classify(local: iface, isSelectedOverlay: iface == .overlay, remoteIsPrivateOrLinkLocal: true)
                    let meter = SimMeter(basis: measured ? .measured : .estimated)
                    let wire = SimWire(meter: measured ? meter : nil)
                    let out = try ledger.dial(sessionId: sid, peerNode: peerTag, destAddr: "192.168.\(rng.next() % 255).\(1 + rng.next() % 250):11436", addrSource: source) {
                        if outcome != "connected" || expected == nil { return DialResult(code: outcome != "connected" ? outcome : "local-network-denied") }
                        return DialResult(code: "connected", meter: measured ? meter : nil, peerPath: expected)
                    }
                    if out.code == "connected" {
                        sess = SessionLedger(node: ledger, sessionId: sid, mode: mode, peerNode: peerTag, peerPath: expected, wire: wire, handshakeRecorded: out.handshakeOverhead ?? 0)
                    }
                case "frame":
                    guard let s = sess else { throw LawViolation("no connection") }
                    guard let kind = FrameKind(rawValue: try step.str("kind")) else { throw LawViolation("unknown frame kind") }
                    var f = LedgerFrame(kind: kind, payloadLen: Int(try step.int("payload")), stream: Int(step.strOrNil("stream") ?? "1") ?? 1,
                                        attemptId: step.strOrNil("attempt"), code: step.strOrNil("code"))
                    let fromA = try step.str("from") == "A"
                    if kind == .HELLO && fromA && f.joinId == nil { f.joinId = s.sessionId }
                    if kind == .PAIR_HELLO && !fromA && f.joinId == nil { f.joinId = rng.b64u(16) }
                    if f.ledgerClass == .attempt {
                        let id = f.attemptId!
                        switch kind {
                        case .INFER_OFFER:
                            let rid = step.strOrNil("request")
                            let idx = attemptCount[rid ?? "", default: 0]
                            attemptCount[rid ?? ""] = idx + 1
                            let ra = s.requesterAttempt(requestId: rid, attemptId: id, index: idx, callerPkg: "com.example.notes", requestedModel: step.strOrNil("model") ?? "qwen3-8b")
                            try ra.begin()
                            attempts[id] = ra
                            try ra.send(f)
                        case .INFER_BODY, .CANCEL:
                            try attempts[id]!.send(f)
                        case .ERROR:
                            if fromA { try attempts[id]!.send(f) } else { attempts[id]!.receive(f) }
                        default: // ACCEPT, DECLINE, HEAD, CHUNK, END: from the lender
                            attempts[id]!.receive(f, claimedModel: nil)
                        }
                    } else if fromA {
                        try s.send(f)
                    } else {
                        try s.receive(f)
                    }
                case "finish":
                    try attempts[try step.str("attempt")]!.finish(status: Int(try step.int("status")), meshCode: step.strOrNil("meshCode"),
                                                                  tokensOut: step.member("tokensOut")?.intValue)
                case "close":
                    sess?.close()
                    sess = nil
                case "refused": throw NotImplemented("INBOUND_REFUSED is the listener's counter; this lane never listens")
                case "request": throw NotImplemented("request-level terminal rows belong to the router (s3-apple-app), not to the mesh lane")
                default: throw LawViolation("unknown L02 step")
                }
            }
        } catch is SessionClosed {
            sess?.close()
        } catch is LedgerUnavailable {
            sess?.close()
        } catch is LedgerWriteError {
            sess?.close()
        }

        let only = i.member("onlyKinds")?.elements?.compactMap(\.stringValue)
        var index: [String: Int64] = [:]
        for r in memory.all() { if let s = r.sessionId, index[s] == nil { index[s] = Int64(index.count + 1) } }
        var out: [JValue] = []
        for r in memory.all() {
            let kind = r.meshKind?.rawValue ?? (r.terminal == true ? "terminal" : "request")
            if let only, !only.contains(kind) { continue }
            var m: [(String, JValue)] = [("k", js(kind)), ("p", r.phase.map { js($0.rawValue) } ?? .null), ("c", r.meshCode.map(js) ?? .null), ("o", jl(r.bytesOut)),
                                         ("i", r.bytesIn.map(jl) ?? .null), ("st", ji(r.status)), ("s", r.sessionId.flatMap { index[$0] }.map(jl) ?? .null)]
            if r.meshKind == .inferSent || r.meshKind == .inferServed { m.append(("a", r.attemptId.map(js) ?? .null)) }
            if let b = r.overheadBasis { m.append(("ob", js(b.rawValue))) }
            out.append(jo(m))
        }
        return .ok(jo([("A", .array(out))]))
    }
}
