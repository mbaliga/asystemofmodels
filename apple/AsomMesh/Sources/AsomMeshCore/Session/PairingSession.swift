// The S (scanner) role of the pairing ceremony over one pairing-mode connection (trust.md 4.3 to 4.6): the pure SFsm decides, this class performs its effects.
// S dials outbound only. The pin of D is the pin the TLS verify block extracted from the chain D presented, compared to the QR's `k` by PeerChainVerifier in
// ExpectPairing mode BEFORE any byte of the ceremony leaves; the transcript is computed here from the two pins and the two nonces, never read from a message.
// Rows: every PAIR_* frame has a PAIRING row on this node, durable before the frame leaves (FC-2) and before a reply to a received frame leaves.
// A registry row is written only after BOTH people approved AND PAIR_COMMIT carried the transcript S computed itself (law L1).

public enum PairingUiEvent: Sendable, Equatable {
    /// The six digits S shows. The person types them on the OTHER device (D); S never types and D never shows a code of its own (R4-T-10).
    case sas(String)
    case paired(Pin)
    case failed(AbortReason)
}

public final class PairingSession: @unchecked Sendable {
    private final class StagedWire: WireOut, @unchecked Sendable {
        var staged: [UInt8] = []
        let connection: PeerConnection
        var meter: TransportMeter? { nil }
        init(_ c: PeerConnection) { connection = c }
        func send(_ frame: LedgerFrame) throws {
            let b = staged
            staged = []
            try connection.write(b)
        }
        func close() { connection.close() }
    }

    private let payload: QrPayload
    private let own: Pin
    private let ownName: String
    private let ownPlatform: Platform
    private let ownKeyTier: KeyTier
    private let registry: PeerRegistry
    private let clock: @Sendable () -> Int64
    private let wire: StagedWire
    private let ledger: SessionLedger
    private let fsm: SFsm
    private let decoder = FrameDecoder(receiver: .tlsClient, mode: .pairing)
    private var state = SState.idle
    private var nonceD: [UInt8] = []
    private var nonceS: [UInt8] = []
    private var peerPlatform = "linux"
    private let onEvent: @Sendable (PairingUiEvent) -> Void
    public private(set) var finished = false

    /// `presentedPin` is the pin the TLS verify block accepted (ExpectPairing mode against the QR's pin); a mismatch never reaches this class.
    public init(payload: QrPayload, ownPin: Pin, ownName: String, platform: Platform, keyTier: KeyTier, registry: PeerRegistry, node: NodeLedger, sessionId: String,
                peerPath: PeerPath?, connection: PeerConnection, handshakeOverhead: Int64, clock: @escaping @Sendable () -> Int64, onEvent: @escaping @Sendable (PairingUiEvent) -> Void) {
        self.payload = payload; own = ownPin; self.ownName = ownName; ownPlatform = platform; ownKeyTier = keyTier; self.registry = registry; self.clock = clock; self.onEvent = onEvent
        wire = StagedWire(connection)
        ledger = SessionLedger(node: node, sessionId: sessionId, mode: .pairing, peerNode: payload.pinD.nodeTag, peerPath: peerPath, wire: wire, handshakeRecorded: handshakeOverhead)
        fsm = SFsm(PairFsmConfig(ownPin: ownPin))
    }

    /// Runs the scan, the confirmation and the dial result through the machine up to PAIR_HELLO. `freshNonceS` is a new 32-byte CSPRNG draw.
    public func start(presentedPin: Pin, freshNonceS: [UInt8]) {
        precondition(freshNonceS.count == 32)
        nonceS = freshNonceS
        state = .confirmConnect(payload)
        apply(fsm.step(state, .userConfirmConnect(yes: true, nowMs: clock())))
        apply(fsm.step(state, .dialResult(presented: presentedPin, freshNonceS: freshNonceS, nowMs: clock())))
    }

    public func receive(_ bytes: [UInt8]) {
        if finished { return }
        for ev in decoder.feed(bytes) {
            if finished { return }
            switch ev {
            case let .frame(f): onFrame(f)
            case .extIgnored: abort(.protocolViolation)
            case .failure: abort(.protocolViolation)
            }
        }
    }

    /// The person approved on S (after comparing the code with what D asks for). S opens its commitment only now.
    public func approve() { step(.localDecision(approve: true)) }
    public func decline() { step(.localDecision(approve: false)) }
    public func cancel() { step(.userCancel) }
    public func connectionLost() { step(.connectionLost) }
    public func tick() { step(.tick(nowMs: clock())) }

    private func step(_ e: SEvent) {
        if finished { return }
        apply(fsm.step(state, e))
    }

    private func abort(_ reason: AbortReason) {
        if finished { return }
        finish(.failed(reason))
    }

    private func finish(_ e: PairingUiEvent) {
        if finished { return }
        finished = true
        ledger.close()
        wire.connection.close()
        onEvent(e)
    }

    private func send(_ type: Int, _ payloadBytes: [UInt8]) -> Bool {
        let raw = RawFrame(type: type, stream: 1, payload: payloadBytes)
        guard let bytes = try? FrameEncoder.encode(raw), let kind = FrameKind(rawValue: FrameTypes.nameOf(type)) else { abort(.protocolViolation); return false }
        wire.staged = bytes
        do { try ledger.send(LedgerFrame(kind: kind, payloadLen: payloadBytes.count, stream: 1)) } catch {
            // a row that is not durable: nothing is sent (FC-2) and the ceremony ends
            finished = true
            onEvent(.failed(.writeFailed))
            return false
        }
        return true
    }

    private func apply(_ s: SStep) {
        state = s.state
        for effect in s.effects {
            if finished { return }
            switch effect {
            case let .sendHello(onWire, proof):
                let hello = PairHello(nonceS: onWire, proof: proof, name: ownName, platform: ownPlatform.rawValue, keyTier: ownKeyTier.rawValue, endpoints: [])
                _ = send(FrameTypes.pairHello, PairMessages.encodeHello(hello))
            case let .showConsent(sas): onEvent(.sas(sas))
            case let .sendDecision(approve, reveal): _ = send(FrameTypes.pairDecision, PairMessages.encodeDecision(PairDecision(approve: approve, reveal: reveal)))
            case .writePairedRow: commitRow()
            case let .sendAck(t): _ = send(FrameTypes.pairCommitAck, PairMessages.encodeCommitAck(PairCommitAck(transcript: t)))
            case let .abort(reason, _): finish(.failed(reason))
            case .done: finish(.paired(payload.pinD))
            case .dial, .showConnectConfirm, .scanRejected: break
            }
        }
    }

    /// Both approvals and the transcript are in: the registry row is written, then (and only then) the machine hears `RowDurable` and the ACK leaves.
    private func commitRow() {
        guard case let .writing(transcript) = state else { return abort(.protocolViolation) }
        let c = PairingCeremony(pin: payload.pinD, label: payload.name, platform: peerPlatform, clazz: .own, transcript: transcript, grantedInbound: [])
        c.remoteApprove()
        c.localApprove()
        switch registry.commitPairing(c, nowMs: clock()) {
        case .changed: step(.rowDurable)
        default: step(.rowWriteFailed)
        }
    }

    private func onFrame(_ f: RawFrame) {
        guard let kind = FrameKind(rawValue: FrameTypes.nameOf(f.type)) else { return abort(.protocolViolation) }
        do { try ledger.receive(LedgerFrame(kind: kind, payloadLen: f.payload.count, stream: 1, code: f.type == FrameTypes.error ? errorCode(f) : nil)) } catch { return abort(.writeFailed) }
        switch f.type {
        case FrameTypes.pairChallenge:
            guard case let .ok(c) = PairMessages.parseChallenge(f.payload) else { return abort(.protocolViolation) }
            nonceD = c.nonceD
            peerPlatform = c.platform
            step(.challengeReceived(nonceD: c.nonceD, nowMs: clock()))
        case FrameTypes.pairDecision:
            guard case let .ok(d) = PairMessages.parseDecision(f.payload) else { return abort(.protocolViolation) }
            step(.remoteDecision(approve: d.approve))
        case FrameTypes.pairCommit:
            guard case let .ok(c) = PairMessages.parseCommit(f.payload) else { return abort(.protocolViolation) }
            step(.commitReceived(transcript: c.transcript))
        case FrameTypes.error:
            step(.errorReceived(code: errorCode(f)))
        default:
            abort(.protocolViolation)
        }
    }

    private func errorCode(_ f: RawFrame) -> String {
        if case let .success(v) = StrictJSON.parse(f.payload), let c = v.member("code")?.stringValue { return ClosedCodes.errorCode(c) }
        return ClosedCodes.unknownError
    }
}
