// The requester half of an asom-mesh/1 session (the TLS client). Pure state machine over frames: it knows nothing about sockets, only a `PeerConnection`
// that carries bytes, so the same code runs over Network.framework on a device and over an in-memory pipe in the Linux tests.
//
// Law of this file (the fail-closed ledger discipline, design 8.4):
//  - the intent row of an attempt is durable before any byte of it leaves (FC-1); if it is not, nothing is sent and the caller tries no further candidate;
//  - the row of every control frame is durable before the frame leaves, and before a reply to a received frame leaves (FC-2: a failure closes the session);
//  - the outcome row is written when the attempt ends, with the frame bytes of the attempt summed per direction.
// A frame for a stream nobody opened, or out of order, is a protocol error. Peer-supplied text never reaches a header, a row or the UI (T15): an ERROR is reduced
// to its closed code, `servedModel` must byte-equal the offered id, and the id the app sees is always the one it offered.
// This lane never listens and never lends: there is no lender side in this file.

public protocol PeerConnection: Sendable {
    func write(_ bytes: [UInt8]) throws
    func close()
}

public struct RequesterIdentity: Sendable {
    public let nodeId: String
    public let name: String
    public let platform: Platform
    public let keyTier: KeyTier
    public let sw: String
    public init(nodeId: String, name: String, platform: Platform, keyTier: KeyTier, sw: String) {
        self.nodeId = nodeId; self.name = name; self.platform = platform; self.keyTier = keyTier; self.sw = sw
    }
}

/// What the requester's router knows about one attempt (the INFER_OFFER carries metadata only; the rows carry the app's package and the request id, the frame never does).
public struct OfferSpec: Sendable {
    public let callerPkg: String
    public let requestId: String?
    public let attemptIndex: Int
    public let model: String
    public let op: InferOp
    public let deadlineMs: Int64
    public let estTokensIn: Int64
    public let maxTokens: Int64
    public let stream: Bool
    public init(callerPkg: String, requestId: String?, attemptIndex: Int, model: String, op: InferOp = .chat, deadlineMs: Int64 = 60_000, estTokensIn: Int64 = 0, maxTokens: Int64 = 1024, stream: Bool) {
        self.callerPkg = callerPkg; self.requestId = requestId; self.attemptIndex = attemptIndex; self.model = model; self.op = op
        self.deadlineMs = deadlineMs; self.estTokensIn = estTokensIn; self.maxTokens = maxTokens; self.stream = stream
    }
}

/// The end of an attempt. `row` is the durable outcome row, or nil when it could not be made durable.
public struct AttemptOutcome: Sendable {
    public let attemptId: String
    public let status: Int
    public let meshCode: String?
    public let terminal: Terminal?
    public let decline: InferDecline?
    public let error: MeshError?
    public let row: RouteRow?
    /// True when the first token was later than the budget and the requester gave the attempt up.
    public let firstTokenLate: Bool
    /// True when INFER_BODY had left: the content reached the peer (reach rises to peer).
    public let contentSent: Bool
}

public protocol AttemptListener: AnyObject, Sendable {
    /// Return false to stop the attempt before the body leaves (a `CANCEL policy-changed` is sent instead).
    func onAccepted(_ accept: InferAccept) -> Bool
    func onHead(_ head: InferHead)
    func onChunk(_ bytes: [UInt8])
    /// The attempt is over and its outcome row (if durable) has been appended.
    func onFinished(_ outcome: AttemptOutcome)
}

public enum StateResult: Sendable {
    case ok(StateDoc)
    case failed(MeshError)
    case lost
}

public enum SessionPhase: Sendable, Equatable { case new, awaitAck, established, closed }

public struct SessionTimers: Sendable {
    /// PROVISIONAL (ERRATA ERR-FX2-2): how long the requester waits for the answer to a STATE_REQ before it gives up on it.
    public static let requestWaitMs: Int64 = 30_000
    /// PROVISIONAL: how long after a CANCEL the requester waits for the attempt to end before it treats the lender as wedged and closes the session.
    public static let cancelGraceMs: Int64 = 30_000
    /// How long the HELLO may wait for its HELLO_ACK (trust T12: the per-path dial budget covers TCP + TLS + HELLO; LAN 1.5 s, overlay 3 s).
    public static let helloWaitMs: Int64 = 3_000
    /// The first token must arrive within 8 s of the body leaving (S3_PLAN failover rule).
    public static let firstTokenBudgetMs: Int64 = 8_000
}

public final class RequesterSession: @unchecked Sendable {
    private enum Stage { case offered, accepted, bodySent }

    private final class Attempt {
        let stream: Int64
        let id: String
        let spec: OfferSpec
        let body: [UInt8]
        let listener: AttemptListener
        let ra: RequesterAttempt
        var stage = Stage.offered
        var cancelSent = false, headSeen = false, firstTokenLate = false, protocolBreach = false
        var lastActivity: Int64 = 0, cancelAt: Int64 = 0, bodySentAt: Int64 = 0
        init(stream: Int64, id: String, spec: OfferSpec, body: [UInt8], listener: AttemptListener, ra: RequesterAttempt) {
            self.stream = stream; self.id = id; self.spec = spec; self.body = body; self.listener = listener; self.ra = ra
        }
    }

    private struct PendingState { let since: Int64; let cb: @Sendable (StateResult) -> Void }

    /// The wire the ledger hands frames to: the encoded bytes are staged by the session just before the ledger calls `send`.
    private final class StagedWire: WireOut, @unchecked Sendable {
        var staged: [UInt8] = []
        var connection: PeerConnection
        var failure: Error?
        var meter: TransportMeter? { nil }  // Network.framework exposes no TLS records: every overhead figure of this lane is ESTIMATED, and the rows say so
        init(_ c: PeerConnection) { connection = c }
        func send(_ frame: LedgerFrame) throws {
            let bytes = staged
            staged = []
            try connection.write(bytes)
        }
        func close() { connection.close() }
    }

    public let identity: RequesterIdentity
    public let peer: Pin
    private let node: NodeLedger
    private let wire: StagedWire
    private let ledger: SessionLedger
    private let clock: @Sendable () -> Int64
    private let ids: @Sendable () -> String
    private let decoder = FrameDecoder(receiver: .tlsClient)
    private let local = VersionRange(minV: 1, maxV: 1)
    private let features: Set<Feature> = []

    public private(set) var phase = SessionPhase.new
    public private(set) var granted: Set<Scope> = []
    public private(set) var limits: Limits?
    private var nextStream: Int64 = 1
    private var attempts: [Int64: Attempt] = [:]
    private var order: [Int64] = []
    private var pendingState: [Int64: PendingState] = [:]
    private var lapsed: [Int64] = []
    private var helloAt: Int64 = 0
    private var openedAt: Int64 = 0
    public private(set) var lastClose: RouteRow?

    /// `sessionId` is the 22-character id the HELLO carries as `sessionNonce` and both DIAL rows already named; `ids` yields fresh 22-character attempt ids.
    public init(identity: RequesterIdentity, peer: Pin, peerNodeTag: String?, peerPath: PeerPath?, sessionId: String, node: NodeLedger, connection: PeerConnection,
                handshakeOverhead: Int64, clock: @escaping @Sendable () -> Int64, ids: @escaping @Sendable () -> String) {
        self.identity = identity; self.peer = peer; self.node = node; self.clock = clock; self.ids = ids
        wire = StagedWire(connection)
        ledger = SessionLedger(node: node, sessionId: sessionId, mode: .established, peerNode: peerNodeTag, peerPath: peerPath, wire: wire, handshakeRecorded: handshakeOverhead)
    }

    public var sessionId: String { ledger.sessionId }
    public var closed: Bool { phase == .closed }
    public var openAttempts: Int { attempts.count + pendingState.count }

    // MARK: sending

    private func ledgerFrame(_ f: RawFrame, code: String? = nil) -> LedgerFrame {
        var attemptId: String?
        var errCode = code
        if f.type == FrameTypes.error, case let .success(v) = StrictJSON.parse(f.payload) {
            attemptId = v.member("attemptId")?.stringValue
            errCode = v.member("code")?.stringValue
        }
        if f.type == FrameTypes.goaway, case let .success(v) = StrictJSON.parse(f.payload) { errCode = v.member("reason")?.stringValue }
        if [FrameTypes.inferOffer, FrameTypes.cancel].contains(f.type), case let .success(v) = StrictJSON.parse(f.payload) { attemptId = v.member("attemptId")?.stringValue }
        let kind = FrameKind(rawValue: FrameTypes.nameOf(f.type)) ?? .EXTENSION
        return LedgerFrame(kind: kind, payloadLen: f.payload.count, stream: Int(f.stream), attemptId: attemptId, code: errCode)
    }

    /// Sends a control frame: its row is durable first (FC-2), then the bytes leave.
    private func sendControl(_ msg: Message, stream: Int64) throws {
        let raw = try MessageCodec.frame(msg, stream: stream)
        wire.staged = try FrameEncoder.encode(raw)
        var lf = ledgerFrame(raw)
        if msg.type == FrameTypes.hello { lf.joinId = ledger.sessionId }
        do { try ledger.send(lf) } catch { fail(.protocolError, send: false); throw error }
    }

    /// Sends one frame of an attempt through its `RequesterAttempt`, so the bytes are counted into the attempt's outcome row.
    private func sendAttemptFrame(_ a: Attempt, _ msg: Message) throws {
        let raw = try MessageCodec.frame(msg, stream: a.stream)
        wire.staged = try FrameEncoder.encode(raw)
        let lf = ledgerFrame(raw)
        try a.ra.send(LedgerFrame(kind: lf.kind, payloadLen: raw.payload.count, stream: Int(raw.stream), attemptId: a.id, code: lf.code))
    }

    // MARK: lifecycle

    /// Sends the HELLO. The row is durable before the first byte; a failure closes the session.
    public func start() throws {
        precondition(phase == .new, "start once")
        let hello = try Hello(endpoints: [], features: features, keyTier: identity.keyTier, minV: local.minV, maxV: local.maxV, name: identity.name, nodeId: identity.nodeId,
                              platform: identity.platform, sessionNonce: ledger.sessionId, sw: identity.sw, ts: max(0, clock()), v: 1)
        helloAt = clock()
        phase = .awaitAck
        try sendControl(.hello(hello), stream: 0)
    }

    /// Bytes arrived from the peer. Frames are decoded incrementally; the first failure ends the session.
    public func receive(_ bytes: [UInt8]) {
        if phase == .closed { return }
        for ev in decoder.feed(bytes) {
            if phase == .closed { return }
            switch ev {
            case let .frame(f): onFrame(f)
            case let .extIgnored(_, stream, app):
                // An extension frame of a non-conforming peer: skipped, CONTROL EXT_IGNORED (received only).
                try? ledger.receive(LedgerFrame(kind: .EXTENSION, payloadLen: Int(app - 9), stream: Int(stream)))
            case let .failure(error, _, _): fail(error)
            }
        }
    }

    /// The transport reported the connection lost.
    public func connectionLost() { closeNow() }

    /// The one orderly end: every open attempt ends as a lost peer (599), pending requests fail, and the SESSION close row is written.
    public func close() { closeNow() }

    private func closeNow() {
        if phase == .closed { return }
        phase = .closed
        // outcome rows first (599 PEER_UNREACHABLE), then SESSION close: SessionLedger.close does both, in that order, for attempts it knows
        var finished: [(Attempt, RouteRow?)] = []
        let pending = pendingState
        pendingState = [:]
        let open = order.compactMap { attempts[$0] }
        lastClose = ledger.close()
        for a in open {
            finished.append((a, nil))
        }
        attempts = [:]
        order = []
        for (a, _) in finished {
            // the row was appended by SessionLedger.close(); the listener learns of the loss after the close row is written
            a.listener.onFinished(AttemptOutcome(attemptId: a.id, status: 599, meshCode: "PEER_UNREACHABLE", terminal: nil, decline: nil, error: nil, row: nil,
                                                 firstTokenLate: a.firstTokenLate, contentSent: a.ra.contentSent))
        }
        for (_, p) in pending { p.cb(.lost) }
        wire.connection.close()
    }

    /// A protocol failure: send `ERROR code` when the connection can still carry it (its row first), then close.
    private func fail(_ code: MeshError, send: Bool = true) {
        if phase == .closed { return }
        if send, !ledger.closed, let e = try? PeerError(code), let raw = try? MessageCodec.frame(.error(e), stream: 1), let bytes = try? FrameEncoder.encode(raw) {
            wire.staged = bytes
            try? ledger.send(ledgerFrame(raw))
        }
        closeNow()
    }

    // MARK: offering

    public enum OfferError: Error, Equatable { case notEstablished, scopeNotGranted, tooManyStreams, closed, bodyTooLarge, invalidOffer }

    /// Offers one attempt to this peer. The intent row is durable before any byte of it leaves; if that cannot be done `LedgerUnavailable` is thrown, nothing was
    /// sent, and the caller tries no further candidate (FC-1).
    @discardableResult
    public func offer(_ spec: OfferSpec, body: [UInt8], listener: AttemptListener) throws -> String {
        guard phase != .closed else { throw OfferError.closed }
        guard phase == .established else { throw OfferError.notEstablished }
        guard granted.contains(.infer) else { throw OfferError.scopeNotGranted }
        guard Int64(body.count) <= WireLimits.inferBodyMax, Int64(body.count) <= (limits?.maxBodyBytes ?? WireLimits.inferBodyMax) else { throw OfferError.bodyTooLarge }
        guard attempts.count < 4 else { throw OfferError.tooManyStreams }
        let id = ids()
        let offer: InferOffer
        do {
            offer = try InferOffer(attemptId: id, deadlineMs: spec.deadlineMs, estTokensIn: spec.estTokensIn, maxTokens: spec.maxTokens, model: spec.model, op: spec.op,
                                   promptBytes: Int64(body.count), stream: spec.stream)
        } catch { throw OfferError.invalidOffer }
        let stream = nextStream
        let ra = ledger.requesterAttempt(requestId: spec.requestId, attemptId: id, index: spec.attemptIndex, callerPkg: spec.callerPkg, requestedModel: spec.model)
        let a = Attempt(stream: stream, id: id, spec: spec, body: body, listener: listener, ra: ra)
        try ra.begin()  // FC-1: throws LedgerUnavailable when the intent row is not durable; nothing has been sent
        nextStream += 2
        a.lastActivity = clock()
        attempts[stream] = a
        order.append(stream)
        do { try sendAttemptFrame(a, .inferOffer(offer)) } catch {
            // the offer bytes could not be handed over: the attempt never started on the wire
            attempts[stream] = nil
            order.removeAll { $0 == stream }
            closeNow()
            throw error
        }
        return id
    }

    public func cancel(attemptId: String, reason: CancelReason) {
        guard let a = attempts.values.first(where: { $0.id == attemptId }), !a.cancelSent, phase != .closed else { return }
        guard let c = try? Cancel(attemptId: a.id, reason: reason) else { return }
        a.cancelSent = true
        a.cancelAt = clock()
        do { try sendAttemptFrame(a, .cancel(c)) } catch { closeNow() }
    }

    public func requestState(_ cb: @escaping @Sendable (StateResult) -> Void) {
        guard phase == .established, granted.contains(.state) else { cb(.failed(.scopeDenied)); return }
        let stream = nextStream
        nextStream += 2
        pendingState[stream] = PendingState(since: clock(), cb: cb)
        do { try sendControl(.stateReq, stream: stream) } catch {
            pendingState[stream] = nil
            cb(.lost)
        }
    }

    // MARK: timers

    /// The requester's own bounds. HELLO_ACK within `helloWaitMs`; an unanswered STATE_REQ fails as lost; an attempt silent for its own `deadlineMs` is cancelled
    /// (`CANCEL deadline`); a first token later than 8 s after the body left is given up (`CANCEL superseded`, `firstTokenLate` on the outcome); and a cancelled
    /// attempt that does not end within `cancelGraceMs` means the lender is wedged: the session closes and every attempt ends as a lost peer.
    public func tick() {
        if phase == .closed { return }
        let now = clock()
        if phase == .awaitAck, now - helloAt >= SessionTimers.helloWaitMs { return closeNow() }
        for (stream, p) in pendingState where now - p.since >= SessionTimers.requestWaitMs {
            pendingState[stream] = nil
            lapsed.append(stream)
            p.cb(.lost)
        }
        for stream in order {
            guard let a = attempts[stream], phase != .closed else { continue }
            if a.cancelSent {
                if now - a.cancelAt >= SessionTimers.cancelGraceMs { return closeNow() }
            } else if a.stage == .bodySent, !a.headSeen, now - a.bodySentAt >= SessionTimers.firstTokenBudgetMs {
                a.firstTokenLate = true
                cancel(attemptId: a.id, reason: .superseded)
            } else if now - a.lastActivity >= a.spec.deadlineMs {
                cancel(attemptId: a.id, reason: .deadline)
            }
        }
    }

    // MARK: receiving

    private func onFrame(_ f: RawFrame) {
        let msg: Message
        switch MessageCodec.parse(f) {
        case let .reject(err, _): return fail(err)
        case let .ok(m): msg = m
        }
        // control frames: the row is durable before anything else happens
        switch msg {
        case .helloAck, .goaway, .stateReq, .state, .revokeNotice, .manifest:
            do { try ledger.receive(ledgerFrame(f)) } catch { return closeNow() }
        case let .error(e) where e.attemptId == nil:
            do { try ledger.receive(ledgerFrame(f)) } catch { return closeNow() }
        default: break
        }
        switch msg {
        case let .helloAck(ack): onAck(ack)
        case .goaway: closeNow()
        case let .error(e):
            if e.attemptId != nil { onAttemptError(f, e) } else if !failPending(f.stream, e.effective) { closeNow() }
        case let .inferAccept(m): known(f, m.attemptId).map { accept($0, m) }
        case let .inferDecline(m): known(f, m.attemptId).map { finish($0, status: 503, code: m.code.rawValue, decline: m) }
        case let .inferHead(m): known(f, m.attemptId).map { head($0, m) }
        case let .inferChunk(bytes): known(f, nil, activity: !bytes.isEmpty).map { chunk($0, bytes) }
        case let .inferEnd(m): known(f, m.attemptId).map { end($0, m) }
        case let .state(doc): state(f, doc)
        case .revokeNotice: break  // noted only; it cannot change trust in either direction
        default: fail(.protocolError)
        }
    }

    private func onAck(_ ack: HelloAck) {
        guard phase == .awaitAck else { return fail(.protocolError) }
        switch Handshake.onAck(local: local, localFeatures: features, ack: ack, tlsPeerNodeId: peer.nodeId) {
        case let .refuse(code): fail(code)
        case let .established(_, g, l, _):
            granted = g
            limits = l
            phase = .established
            openedAt = clock()
        }
    }

    private func known(_ f: RawFrame, _ id: String?, activity: Bool = true) -> Attempt? {
        guard let a = attempts[f.stream], id == nil || a.id == id else {
            if attempts[f.stream] == nil, let i = lapsed.firstIndex(of: f.stream) {
                lapsed.remove(at: i)  // the one late reply of a request this side gave up on is ignored once
                return nil
            }
            fail(.protocolError)
            return nil
        }
        a.ra.receive(ledgerFrameForAttempt(f, a))
        if activity { a.lastActivity = clock() }
        return a
    }

    private func ledgerFrameForAttempt(_ f: RawFrame, _ a: Attempt) -> LedgerFrame {
        var lf = ledgerFrame(f)
        if lf.attemptId == nil { lf = LedgerFrame(kind: lf.kind, payloadLen: f.payload.count, stream: Int(f.stream), attemptId: a.id, code: lf.code) }
        return lf
    }

    private func accept(_ a: Attempt, _ m: InferAccept) {
        guard a.stage == .offered else { return fail(.protocolError) }
        // T15: the lender's name for the model must byte-equal the id this side offered
        guard PeerText.servedModelMatches(offered: a.spec.model, claimed: m.servedModel) else { a.protocolBreach = true; return finishProtocolError(a) }
        a.stage = .accepted
        let go = a.listener.onAccepted(m) && !a.cancelSent
        if !go {
            if !a.cancelSent { cancel(attemptId: a.id, reason: .policyChanged) }
            return
        }
        do { try sendAttemptFrame(a, .inferBody(a.body)) } catch { return closeNow() }
        a.stage = .bodySent
        a.bodySentAt = clock()
        a.lastActivity = a.bodySentAt
    }

    private func head(_ a: Attempt, _ m: InferHead) {
        guard a.stage == .bodySent, !a.headSeen else { return fail(.protocolError) }
        guard PeerText.servedModelMatches(offered: a.spec.model, claimed: m.servedModel) else { a.protocolBreach = true; return finishProtocolError(a) }
        a.headSeen = true
        a.ra.receive(LedgerFrame(kind: .INFER_HEAD, payloadLen: 0, stream: Int(a.stream), attemptId: a.id), claimedModel: nil)
        a.listener.onHead(m)
    }

    private func chunk(_ a: Attempt, _ bytes: [UInt8]) {
        guard a.headSeen else { return fail(.protocolError) }
        a.listener.onChunk(bytes)
    }

    private func end(_ a: Attempt, _ m: InferEnd) {
        guard a.stage == .bodySent || a.cancelSent else { return fail(.protocolError) }
        finish(a, status: m.status, code: m.terminal == .done ? nil : m.terminal.rawValue.uppercased(), terminal: m.terminal)
    }

    private func onAttemptError(_ f: RawFrame, _ e: PeerError) {
        guard let a = attempts[f.stream], a.id == e.attemptId else { return fail(.protocolError) }
        a.ra.receive(LedgerFrame(kind: .ERROR, payloadLen: f.payload.count, stream: Int(f.stream), attemptId: a.id, code: e.effective.rawValue))
        finish(a, status: 503, code: e.effective.rawValue, error: e.effective)
        if e.effective == .peerNotPaired { closeNow() }
    }

    private func failPending(_ stream: Int64, _ code: MeshError) -> Bool {
        guard let p = pendingState.removeValue(forKey: stream) else {
            if let i = lapsed.firstIndex(of: stream) { lapsed.remove(at: i); return true }
            return false
        }
        p.cb(.failed(code))
        return true
    }

    private func state(_ f: RawFrame, _ doc: StateDoc) {
        guard let p = pendingState.removeValue(forKey: f.stream) else {
            if let i = lapsed.firstIndex(of: f.stream) { lapsed.remove(at: i); return }
            return fail(.protocolError)
        }
        p.cb(.ok(doc))
    }

    private func finishProtocolError(_ a: Attempt) {
        // The lender broke the contract of this stream: the attempt ends PROTOCOL_ERROR and the session ends with it (nothing more is trusted from this peer).
        finish(a, status: 502, code: MeshError.protocolError.rawValue, error: .protocolError)
        fail(.protocolError)
    }

    private func finish(_ a: Attempt, status: Int, code: String?, terminal: Terminal? = nil, decline: InferDecline? = nil, error: MeshError? = nil) {
        attempts[a.stream] = nil
        order.removeAll { $0 == a.stream }
        let row = try? a.ra.finish(status: status, meshCode: code, tokensOut: nil)
        let outcome = AttemptOutcome(attemptId: a.id, status: status, meshCode: code, terminal: terminal, decline: decline, error: error, row: row,
                                     firstTokenLate: a.firstTokenLate, contentSent: a.ra.contentSent)
        if row == nil && !a.protocolBreach { /* the intent row stays the truthful "outcome unknown"; FC discipline: nothing further depends on it */ }
        a.listener.onFinished(outcome)
    }
}
