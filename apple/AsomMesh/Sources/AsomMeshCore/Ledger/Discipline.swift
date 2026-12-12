// The write-ahead discipline of LAB_SPEC 7.6 and 7.7, requester (dialer) role only. FAIL-CLOSED (design 8.4; FC-1..FC-5):
//  - the DIAL intent row is durable BEFORE the connect (law L-L14); an intent failure means no SYN;
//  - `send` appends a control frame's row and only then hands the frame to the wire;
//  - `receive` appends the frame's row before it returns, so any reply is sent after the row is durable;
//  - a requester attempt's intent row is durable before any byte of the attempt leaves (D1), its outcome row is written after the last frame (D2);
//  - a control-row failure closes the session (FC-2) and sends nothing further, not even a GOAWAY.
// There is no lender side here: this lane never listens, never accepts an offer and never serves.
import Foundation

/// An append that did not become durable. The caller sends nothing further that depends on the row.
public struct LedgerWriteError: Error, Sendable { public let message: String; public init(_ m: String) { message = m } }
/// An intent row could not be made durable, so nothing was sent and no further candidate is tried (LEDGER_UNAVAILABLE).
public struct LedgerUnavailable: Error, Sendable { public init() {} }
/// FC-2: the session was closed because a control row could not be appended.
public struct SessionClosed: Error, Sendable { public let message: String; public init(_ m: String) { message = m } }

/// The only operation a sink offers is `append`: rows are never updated or deleted. `append` returns only after the row is durable and throws when it is not.
public protocol RowSink: Sendable {
    func append(_ row: RouteRow) throws
}

public final class MemorySink: RowSink, @unchecked Sendable {
    private let lock = NSLock()
    private var rows: [RouteRow] = []
    public init() {}
    public func append(_ row: RouteRow) throws {
        let v = row.violations()
        if !v.isEmpty { throw LedgerWriteError("malformed row: \(v.joined(separator: "; "))") }
        lock.withLock { rows.append(row) }
    }
    public func all() -> [RouteRow] { lock.withLock { rows } }
}

/// Wraps a sink and throws at the append indexes in `failAt` (0-based, counted over every append attempt). With `sticky` every append from the first injected failure on throws too.
public final class CrashInjectingSink: RowSink, @unchecked Sendable {
    public enum Mode: Sendable { case beforeWrite, afterWrite }
    private let inner: RowSink
    private let failAt: Set<Int>
    private let mode: Mode
    private let sticky: Bool
    private let lock = NSLock()
    public private(set) var attempts = 0
    public private(set) var failures = 0

    public init(_ inner: RowSink, failAt: Set<Int>, mode: Mode = .beforeWrite, sticky: Bool = false) {
        self.inner = inner; self.failAt = failAt; self.mode = mode; self.sticky = sticky
    }

    public func append(_ row: RouteRow) throws {
        let failing: Bool = lock.withLock {
            let index = attempts
            attempts += 1
            let f = failAt.contains(index) || (sticky && failures > 0)
            if f { failures += 1 }
            return f
        }
        if failing {
            if mode == .afterWrite { try inner.append(row) }
            throw LedgerWriteError("injected failure")
        }
        try inner.append(row)
    }
}

/// What a transport can measure about one connection. Network.framework does not expose TLS records, so the Apple transport supplies none and every
/// overhead figure of this lane is ESTIMATED (and says so on the row).
public protocol TransportMeter: Sendable {
    var basis: OverheadBasis { get }
    func networkBytes() -> Int64
    func plaintextBytes() -> Int64
    func handshakeNetworkBytes() -> Int64
}

/// The frames leave through here: `send` hands the frame's bytes to the TLS engine, `close` closes the connection.
public protocol WireOut: Sendable {
    var meter: TransportMeter? { get }
    func send(_ frame: LedgerFrame) throws
    func close()
}

public enum IfaceKind: String, Sendable { case wifi, ethernet, overlay, cellular, other }

public enum PeerPathRule {
    /// `peerPath` comes from the connected socket's local interface, never guessed. Anything else is refused before TLS (trust.md 6.6), so no third value exists.
    public static func classify(local: IfaceKind, isSelectedOverlay: Bool, remoteIsPrivateOrLinkLocal: Bool) -> PeerPath? {
        if local == .overlay && isSelectedOverlay { return .overlay }
        if (local == .wifi || local == .ethernet) && remoteIsPrivateOrLinkLocal { return .lan }
        return nil
    }
}

/// One node's ledger handle. It knows whether the last write failed (FC-2: an intent append is always ATTEMPTED, so a write that succeeds clears the mark).
public final class NodeLedger: @unchecked Sendable {
    public let nodeTag: String
    private let sink: RowSink
    private let clock: @Sendable () -> Int64
    public private(set) var unavailable = false

    public init(nodeTag: String, sink: RowSink, clock: @escaping @Sendable () -> Int64) {
        self.nodeTag = nodeTag; self.sink = sink; self.clock = clock
    }

    public func now() -> Int64 { clock() }

    public func append(_ row: RouteRow) throws {
        do {
            try sink.append(row)
            unavailable = false
        } catch {
            unavailable = true
            throw error
        }
    }

    /// FC-1 helper: an intent append that maps any write failure to LedgerUnavailable.
    public func appendIntent(_ row: RouteRow) throws {
        precondition(row.phase == .intent, "appendIntent takes an intent row")
        do { try append(row) } catch { throw LedgerUnavailable() }
    }
}

public enum SessionMode: String, Sendable { case established, pairing }

/// What `connect()` made. `connection` is closed by `dial` when the DIAL outcome row cannot be made durable.
public struct DialResult: Sendable {
    public let code: String
    public let meter: TransportMeter?
    public let peerPath: PeerPath?
    public let connection: (@Sendable () -> Void)?
    public init(code: String, meter: TransportMeter? = nil, peerPath: PeerPath? = nil, connection: (@Sendable () -> Void)? = nil) {
        self.code = code; self.meter = meter; self.peerPath = peerPath; self.connection = connection
    }
}

public struct DialOutcome: Sendable {
    public let code: String
    public let handshakeOverhead: Int64?
    public let basis: OverheadBasis?
}

extension NodeLedger {
    /// Outbound connect: the `DIAL` intent is durable BEFORE the SYN (law L-L14); the outcome carries the handshake overhead. The dialer generates the
    /// session id before the intent, so the DIAL rows already name it. An intent failure means no SYN.
    public func dial(sessionId: String, peerNode: String?, destAddr: String, addrSource: String, connect: () throws -> DialResult) throws -> DialOutcome {
        func dialRow(_ phase: LedgerPhase, _ code: String?, _ status: Int, _ overhead: Int64?, _ basis: OverheadBasis?, _ path: PeerPath? = nil) -> RouteRow {
            RouteRow(ts: now(), callerPkg: "peer:\(peerNode ?? "unknown")", requestedModel: "", egress: .peer, status: status, attemptId: sessionId, phase: phase, peerNode: peerNode,
                     peerPath: path, meshKind: .dial, bytesIn: phase == .intent ? nil : 0, meshCode: code, destAddr: destAddr, addrSource: addrSource,
                     overheadBytes: overhead, overheadBasis: basis, sessionId: sessionId)
        }
        try appendIntent(dialRow(.intent, nil, 0, nil, nil))
        let result = try connect()
        if !RouteRow.dialCodes.contains(result.code) {
            result.connection?()
            preconditionFailure("a DIAL outcome is a closed code, not '\(result.code)'")
        }
        let ok = result.code == "connected"
        let basis: OverheadBasis? = ok ? (result.meter?.basis ?? .estimated) : nil
        let overhead: Int64? = !ok ? nil : ((result.meter != nil && basis == .measured) ? result.meter!.handshakeNetworkBytes() : Overhead.handshakeEstimatePerSession)
        do {
            try append(dialRow(.outcome, result.code, ok ? 200 : 599, overhead, basis, ok ? result.peerPath : nil))
        } catch {
            result.connection?()
            throw LedgerUnavailable()
        }
        return DialOutcome(code: result.code, handshakeOverhead: overhead, basis: basis)
    }
}

/// The dialer's side of one session. Every attempt frame goes through a `RequesterAttempt`.
public final class SessionLedger: @unchecked Sendable {
    public let node: NodeLedger
    public let sessionId: String
    public let mode: SessionMode
    private let peerNode: String?
    private let peerPath: PeerPath?
    private let wire: WireOut
    private var handshakeRecorded: Int64

    /// The cross-node join id carried in `attemptId` on session-scoped rows: the HELLO nonce (= the session id), or the derived pairing id.
    public var joinId: String?
    public private(set) var closed = false
    public private(set) var closedByLedgerFailure = false
    private var flushOut: [Int64] = [], flushIn: [Int64] = []
    private var requesterAttempts: [(String, RequesterAttempt)] = []
    private var totalOut: Int64 = 0, totalIn: Int64 = 0, coveredOut: Int64 = 0, coveredIn: Int64 = 0

    public init(node: NodeLedger, sessionId: String, mode: SessionMode, peerNode: String?, peerPath: PeerPath?, wire: WireOut, handshakeRecorded: Int64 = 0) {
        self.node = node; self.sessionId = sessionId; self.mode = mode; self.peerNode = peerNode; self.peerPath = peerPath; self.wire = wire
        self.handshakeRecorded = handshakeRecorded
        self.joinId = mode == .established ? sessionId : nil
    }

    var peer: String? { peerNode }
    var path: PeerPath? { peerPath }

    func row(_ kind: MeshKind, _ code: String?, phase: LedgerPhase? = nil, bytesOut: Int64 = 0, bytesIn: Int64? = 0, status: Int = 200, overhead: Int64? = nil, basis: OverheadBasis? = nil) -> RouteRow {
        RouteRow(ts: node.now(), callerPkg: "peer:\(peerNode ?? "unknown")", requestedModel: "", egress: .peer, bytesOut: bytesOut, latencyMs: 0, status: status, attemptId: joinId,
                 phase: phase, peerNode: peerNode, peerPath: peerPath, meshKind: kind, bytesIn: bytesIn, meshCode: code, overheadBytes: overhead, overheadBasis: basis, sessionId: sessionId)
    }

    func cover(_ r: RouteRow) {
        coveredOut += r.bytesOut
        coveredIn += r.bytesIn ?? 0
    }

    func appendControl(_ r: RouteRow) throws {
        do {
            try node.append(r)
            cover(r)
        } catch {
            failClosed()
            throw SessionClosed("control row not durable; session closed (FC-2)")
        }
    }

    /// FC-2: nothing further on the session; close the connection; attempt the SESSION close row.
    func failClosed() {
        if closed { return }
        closedByLedgerFailure = true
        closed = true
        wire.close()
        try? node.append(closeRow("close:ledger-failure", 503))
    }

    /// The SESSION close row carries every application byte that no other row of the session holds, so the rows of a session always add up to the plaintext that crossed it.
    private func closeRow(_ code: String, _ status: Int) -> RouteRow {
        let meter = wire.meter
        let basis = meter?.basis ?? .estimated
        let overhead: Int64 = (meter != nil && basis == .measured) ? meter!.networkBytes() - meter!.plaintextBytes() - handshakeRecorded : Overhead.estimatedRecords(flushOut + flushIn)
        return row(.session, code, bytesOut: max(0, totalOut - coveredOut), bytesIn: max(0, totalIn - coveredIn), status: status, overhead: overhead, basis: basis)
    }

    func handOff(_ frame: LedgerFrame) throws {
        if closed { throw SessionClosed("session closed") }
        try wire.send(frame)
        flushOut.append(frame.appBytes)
        totalOut += frame.appBytes
    }

    func countReceived(_ frame: LedgerFrame) {
        flushIn.append(frame.appBytes)
        totalIn += frame.appBytes
    }

    /// A control frame leaves: its row is durable first.
    public func send(_ frame: LedgerFrame) throws {
        if closed { throw SessionClosed("session closed") }
        precondition(frame.ledgerClass != .attempt, "attempt frames go through an attempt")
        let shape = FrameRows.shape(frame, sent: true)!
        try appendControl(row(shape.meshKind, shape.meshCode, bytesOut: frame.appBytes, bytesIn: 0))
        try handOff(frame)
    }

    /// The row is durable when this returns; the caller may now reply.
    public func receive(_ frame: LedgerFrame) throws {
        if closed { throw SessionClosed("session closed") }
        precondition(frame.ledgerClass != .attempt, "attempt frames go through an attempt")
        if let j = frame.joinId, joinId == nil { joinId = j }
        let shape = FrameRows.shape(frame, sent: false)!
        try appendControl(row(shape.meshKind, shape.meshCode, bytesOut: 0, bytesIn: frame.appBytes))
        countReceived(frame)
    }

    /// Session close: every attempt still open gets its outcome row first (`599 PEER_UNREACHABLE`), then `SESSION` close with the uncovered application bytes,
    /// `overheadBytes` and its basis. If one of those outcome rows cannot be made durable the session ends as a ledger failure (`close:ledger-failure`, 503).
    @discardableResult
    public func close(code: String = "close") -> RouteRow? {
        if closed { return nil }
        closed = true
        wire.close()
        var failed = false
        for (_, a) in requesterAttempts where !a.abort() { failed = true }
        if failed { closedByLedgerFailure = true }
        let r = failed ? closeRow("close:ledger-failure", 503) : closeRow(code, 200)
        do { try node.append(r) } catch {
            closedByLedgerFailure = true
            return nil
        }
        return r
    }

    public func requesterAttempt(requestId: String?, attemptId: String, index: Int, callerPkg: String, requestedModel: String) -> RequesterAttempt {
        let a = RequesterAttempt(session: self, requestId: requestId, attemptId: attemptId, index: index, callerPkg: callerPkg, requestedModel: requestedModel)
        requesterAttempts.append((attemptId, a))
        return a
    }
}

/// The requester's side of one peer attempt: the intent row is durable before any byte of the attempt (D1), the outcome row is written after the last frame
/// with the attempt's frame bytes summed per direction (D2).
public final class RequesterAttempt: @unchecked Sendable {
    private let session: SessionLedger
    private let requestId: String?
    public let attemptId: String
    private let index: Int
    private let callerPkg: String
    private let requestedModel: String
    private var begun = false, finished = false
    private var startTs: Int64 = 0
    private var bytesOut: Int64 = 0, bytesIn: Int64 = 0
    private var claimedModel: String?
    /// True once `INFER_BODY` was handed to the wire: content reached the peer, so reach rises to peer (an offer alone does not).
    public private(set) var contentSent = false

    init(session: SessionLedger, requestId: String?, attemptId: String, index: Int, callerPkg: String, requestedModel: String) {
        self.session = session; self.requestId = requestId; self.attemptId = attemptId; self.index = index; self.callerPkg = callerPkg; self.requestedModel = requestedModel
    }

    /// What the peer called the serving model in its `INFER_HEAD`: a CLAIM, written on the outcome row as `peer:<nodeTag>` / claimed model.
    public var servedBy: (String, String)? { claimedModel.map { ("peer:\(session.peer ?? "unknown")", $0) } }

    private func base(_ phase: LedgerPhase, _ status: Int, _ bytesOut: Int64, _ bytesIn: Int64?, _ code: String?, _ tokensOut: Int64?) -> RouteRow {
        RouteRow(ts: session.node.now(), callerPkg: callerPkg, requestedModel: requestedModel, servedProvider: phase == .outcome ? servedBy?.0 : nil,
                 servedModel: phase == .outcome ? servedBy?.1 : nil, egress: .peer, bytesOut: bytesOut, tokensOut: tokensOut,
                 latencyMs: phase == .outcome ? session.node.now() - startTs : 0, status: status, requestId: requestId, attemptId: attemptId, phase: phase,
                 attemptIndex: index, peerNode: session.peer, peerPath: session.path, meshKind: .inferSent, bytesIn: bytesIn, meshCode: code, sessionId: session.sessionId)
    }

    /// FC-1: on failure nothing has been sent, and the caller tries no further peer or cloud candidate.
    public func begin() throws {
        precondition(!begun, "intent already written")
        startTs = session.node.now()
        try session.node.appendIntent(base(.intent, 0, 0, nil, nil, nil))
        begun = true
    }

    public func send(_ frame: LedgerFrame) throws {
        precondition(begun, "no byte of an attempt leaves before its intent row is durable")
        precondition(!finished, "nothing of an attempt leaves after its outcome row: those bytes would be in no row")
        precondition(frame.ledgerClass == .attempt && frame.attemptId == attemptId, "not a frame of this attempt")
        try session.handOff(frame)
        bytesOut += frame.appBytes
        if frame.kind == .INFER_BODY { contentSent = true }
    }

    /// A frame of this attempt arrived. `claimedModel` is the `servedModel` of an `INFER_HEAD`. After the outcome row a late frame is counted by the session
    /// (its close row carries the bytes), not by the attempt.
    public func receive(_ frame: LedgerFrame, claimedModel: String? = nil) {
        precondition(begun, "frame before intent")
        precondition(frame.ledgerClass == .attempt && frame.attemptId == attemptId, "not a frame of this attempt")
        session.countReceived(frame)
        if finished { return }
        bytesIn += frame.appBytes
        if frame.kind == .INFER_HEAD, let c = claimedModel { self.claimedModel = c }
    }

    /// `tokensOut` is the requester's own estimate; the peer's claim is never written.
    @discardableResult
    public func finish(status: Int, meshCode: String?, tokensOut: Int64?) throws -> RouteRow {
        precondition(begun && !finished, "one outcome per attempt, after its intent")
        let r = base(.outcome, status, bytesOut, bytesIn, meshCode, tokensOut)
        try session.node.append(r)
        finished = true
        session.cover(r)
        return r
    }

    /// The session ended with this attempt open: its outcome row, `599 PEER_UNREACHABLE`. False when the row is not durable.
    func abort() -> Bool {
        if !begun || finished { return true }
        return (try? finish(status: 599, meshCode: "PEER_UNREACHABLE", tokensOut: nil)) != nil
    }
}
