// The S (scanner) role of pairing (trust.md 4.3 to 4.6 as amended by revision 4, R4-T-10). A pure function of (state, event): no clock, no
// randomness, no I/O. The effects are returned in order and the host performs them. There is no D machine here: this lane never displays a QR,
// never opens a pairing window and never listens.
//
// Under the R3 profile (the only one a host can use; R0_COMPAT is not ported) S commits to `nonce_S` before D chooses `nonce_D` and opens it only
// with its own approval, and a `PAIRING_WINDOW_CLOSED` from D while S waits for the challenge is D's verdict, not S's clock.

public enum Refusal: String, Sendable { case pairingWindowClosed = "PAIRING_WINDOW_CLOSED", pairingProofInvalid = "PAIRING_PROOF_INVALID", pairingRefused = "PAIRING_REFUSED", protocolError = "PROTOCOL_ERROR" }

public enum AbortReason: String, Sendable {
    case declinedLocal = "DECLINED_LOCAL", declinedRemote = "DECLINED_REMOTE", timeout = "TIMEOUT", connectionLost = "CONNECTION_LOST", cancelled = "CANCELLED"
    case protocolViolation = "PROTOCOL", writeFailed = "WRITE_FAILED", revokedPeer = "REVOKED_PEER", peerExists = "PEER_EXISTS", registryUnreadable = "REGISTRY_UNREADABLE"
    case windowExpired = "WINDOW_EXPIRED", triesExhausted = "TRIES_EXHAUSTED", transcriptMismatch = "TRANSCRIPT_MISMATCH"
}

/// What the host must do.
public enum PairEffect: Sendable, Equatable {
    case dial(QrEndpoint)
    case sendHello(nonceS: [UInt8], proof: [UInt8])
    case sendDecision(approve: Bool, reveal: [UInt8]?)
    case showConsent(sas: String)
    case showConnectConfirm(name: String)
    case scanRejected(QrReject)
    /// Durably write the PAIRED row. The acknowledgement is sent only after the host reports the row durable.
    case writePairedRow
    case sendAck(transcript: [UInt8])
    case abort(AbortReason, Refusal?)
    case done

    /// One stable line per effect for the vectors: the name, and the few arguments that tie it to the proof, SAS or transcript functions.
    public var describe: String {
        func hex8(_ b: [UInt8]) -> String { Hashes.hex(Array(b.prefix(4))) }
        switch self {
        case let .dial(e): return "Dial(\(e))"
        case let .sendHello(_, proof): return "SendHello(\(hex8(proof)))"
        case let .sendDecision(approve, reveal): return reveal == nil ? "SendDecision(\(approve))" : "SendDecision(\(approve),reveal)"
        case let .showConsent(sas): return "ShowConsent(\(sas))"
        case let .showConnectConfirm(name): return "ShowConnectConfirm(\(name))"
        case let .scanRejected(c): return "ScanRejected(\(c.rawValue))"
        case .writePairedRow: return "WritePairedRow"
        case let .sendAck(t): return "SendAck(\(hex8(t)))"
        case let .abort(r, f): return "Abort(\(r.rawValue),\(f?.rawValue ?? "-"))"
        case .done: return "Done"
        }
    }
}

public struct PairFsmConfig: Sendable {
    public let ownPin: Pin
    public let decisionTimeoutMs: Int64
    public init(ownPin: Pin, decisionTimeoutMs: Int64 = 120_000) {
        self.ownPin = ownPin
        self.decisionTimeoutMs = decisionTimeoutMs
    }
}

public enum SState: Sendable {
    case idle
    case confirmConnect(QrPayload)
    case dialing(QrPayload, index: Int)
    /// `nonceS` is the nonce S drew. Only its commitment went on the wire; the nonce itself leaves S with S's approval.
    case sentHello(QrPayload, nonceS: [UInt8])
    case awaitDecisions(QrPayload, nonceS: [UInt8], nonceD: [UInt8], deadlineMs: Int64, local: Bool, remote: Bool)
    case awaitCommit(QrPayload, nonceS: [UInt8], nonceD: [UInt8], deadlineMs: Int64)
    case writing(transcript: [UInt8])
    case done
    case failed(AbortReason, code: String?)

    public var kind: String {
        switch self {
        case .idle: return "IDLE"
        case .confirmConnect: return "CONFIRM_CONNECT"
        case .dialing: return "DIALING"
        case .sentHello: return "SENT_HELLO"
        case let .awaitDecisions(_, _, _, _, local, remote): return local ? "AWAIT_LOCAL" : (remote ? "AWAIT_REMOTE" : "AWAIT_NONE")
        case .awaitCommit: return "AWAIT_COMMIT"
        case .writing: return "WRITING"
        case .done: return "DONE"
        case .failed: return "FAILED"
        }
    }
}

public enum SEvent: Sendable {
    case scanned(QrParse)
    case userConfirmConnect(yes: Bool, nowMs: Int64)
    /// The dial finished: `presented` is the pin of the chain TLS presented, or nil when the connection failed. `freshNonceS` is a new CSPRNG draw.
    case dialResult(presented: Pin?, freshNonceS: [UInt8], nowMs: Int64)
    case challengeReceived(nonceD: [UInt8], nowMs: Int64)
    case errorReceived(code: String)
    case localDecision(approve: Bool)
    case remoteDecision(approve: Bool)
    case commitReceived(transcript: [UInt8])
    case rowDurable
    case rowWriteFailed
    case tick(nowMs: Int64)
    case userCancel
    case connectionLost
}

public struct SStep: Sendable {
    public let state: SState
    public let effects: [PairEffect]
    public var signature: String { state.kind + ":" + effects.map(\.describe).joined(separator: ",") }
}

public struct SFsm: Sendable {
    private let cfg: PairFsmConfig
    public init(_ cfg: PairFsmConfig) { self.cfg = cfg }

    private func same(_ s: SState, _ e: PairEffect...) -> SStep { SStep(state: s, effects: e) }
    private func fail(_ reason: AbortReason, _ code: String?, before: [PairEffect] = []) -> SStep {
        SStep(state: .failed(reason, code: code), effects: before + [.abort(reason, nil)])
    }

    public func step(_ s: SState, _ e: SEvent) -> SStep {
        switch s {
        case .idle: return idle(e)
        case let .confirmConnect(p): return confirm(p, e, s)
        case let .dialing(p, index): return dialing(p, index, e, s)
        case let .sentHello(p, nonceS): return sentHello(p, nonceS, e, s)
        case let .awaitDecisions(p, nS, nD, dl, local, remote): return awaiting(p, nS, nD, dl, local, remote, e, s)
        case let .awaitCommit(p, nS, nD, dl): return awaitCommit(p, nS, nD, dl, e, s)
        case let .writing(t): return writing(t, e, s)
        case .done, .failed: return same(s)
        }
    }

    private func idle(_ e: SEvent) -> SStep {
        guard case let .scanned(parse) = e else { return same(.idle) }
        switch parse {
        case let .ok(p): return SStep(state: .confirmConnect(p), effects: [.showConnectConfirm(name: p.name)])
        case let .reject(code, _): return same(.idle, .scanRejected(code))
        }
    }

    private func confirm(_ p: QrPayload, _ e: SEvent, _ s: SState) -> SStep {
        switch e {
        case let .userConfirmConnect(yes, _): return yes ? SStep(state: .dialing(p, index: 0), effects: [.dial(p.endpoints[0])]) : same(.idle)
        case .userCancel: return same(.idle)
        default: return same(s)
        }
    }

    private func dialing(_ p: QrPayload, _ index: Int, _ e: SEvent, _ s: SState) -> SStep {
        switch e {
        case let .dialResult(presented, freshNonceS, _):
            if let pr = presented, pr.equalsConstantTime(p.pinD) {
                let onWire = PairCrypto.commitNonce(freshNonceS)
                let proof = PairCrypto.proof(secret: p.secret, pinD: p.pinD, pinS: cfg.ownPin, nonceS: onWire)
                return SStep(state: .sentHello(p, nonceS: freshNonceS), effects: [.sendHello(nonceS: onWire, proof: proof)])
            }
            if index + 1 < p.endpoints.count { return SStep(state: .dialing(p, index: index + 1), effects: [.dial(p.endpoints[index + 1])]) }
            return fail(.connectionLost, nil)
        case .userCancel: return fail(.cancelled, nil)
        default: return same(s)
        }
    }

    private func sentHello(_ p: QrPayload, _ nonceS: [UInt8], _ e: SEvent, _ s: SState) -> SStep {
        switch e {
        case let .challengeReceived(nonceD, nowMs):
            return SStep(state: .awaitDecisions(p, nonceS: nonceS, nonceD: nonceD, deadlineMs: nowMs + cfg.decisionTimeoutMs, local: false, remote: false),
                         effects: [.showConsent(sas: PairCrypto.sas(pinD: p.pinD, pinS: cfg.ownPin, nonceS: nonceS, nonceD: nonceD))])
        case let .errorReceived(code):
            let why: AbortReason = code == Refusal.pairingWindowClosed.rawValue ? .windowExpired : .declinedRemote
            return SStep(state: .failed(why, code: code), effects: [.abort(why, nil)])
        case .connectionLost: return fail(.connectionLost, nil)
        case .userCancel: return fail(.cancelled, nil)
        case .remoteDecision, .commitReceived: return fail(.protocolViolation, "PROTOCOL_ERROR")
        default: return same(s)
        }
    }

    private func awaiting(_ p: QrPayload, _ nS: [UInt8], _ nD: [UInt8], _ dl: Int64, _ local: Bool, _ remote: Bool, _ e: SEvent, _ s: SState) -> SStep {
        switch e {
        case let .localDecision(approve):
            if !approve { return fail(.declinedLocal, nil, before: [.sendDecision(approve: false, reveal: nil)]) }
            if local { return same(s) }
            let next: SState = remote ? .awaitCommit(p, nonceS: nS, nonceD: nD, deadlineMs: dl) : .awaitDecisions(p, nonceS: nS, nonceD: nD, deadlineMs: dl, local: true, remote: false)
            return SStep(state: next, effects: [.sendDecision(approve: true, reveal: nS)])
        case let .remoteDecision(approve):
            if !approve { return fail(.declinedRemote, "PAIRING_REFUSED") }
            if remote { return same(s) }
            let next: SState = local ? .awaitCommit(p, nonceS: nS, nonceD: nD, deadlineMs: dl) : .awaitDecisions(p, nonceS: nS, nonceD: nD, deadlineMs: dl, local: false, remote: true)
            return SStep(state: next, effects: [])
        case .commitReceived: return fail(.protocolViolation, "PROTOCOL_ERROR")
        case let .errorReceived(code): return SStep(state: .failed(.declinedRemote, code: code), effects: [.abort(.declinedRemote, nil)])
        case let .tick(now): return now >= dl ? fail(.timeout, nil) : same(s)
        case .userCancel: return fail(.declinedLocal, nil, before: [.sendDecision(approve: false, reveal: nil)])
        case .connectionLost: return fail(.connectionLost, nil)
        default: return same(s)
        }
    }

    private func awaitCommit(_ p: QrPayload, _ nS: [UInt8], _ nD: [UInt8], _ dl: Int64, _ e: SEvent, _ s: SState) -> SStep {
        switch e {
        case let .commitReceived(transcript):
            // The transcript is never taken from a message: S computes it from the pins TLS presented and the two nonces.
            let mine = PairCrypto.transcript(pinD: p.pinD, pinS: cfg.ownPin, nonceS: nS, nonceD: nD)
            if PairCrypto.transcriptMatches(expected: mine, presented: transcript) { return SStep(state: .writing(transcript: mine), effects: [.writePairedRow]) }
            return fail(.transcriptMismatch, nil)
        case let .errorReceived(code): return SStep(state: .failed(.declinedRemote, code: code), effects: [.abort(.declinedRemote, nil)])
        case let .tick(now): return now >= dl ? fail(.timeout, nil) : same(s)
        case .userCancel: return fail(.declinedLocal, nil, before: [.sendDecision(approve: false, reveal: nil)])
        case .connectionLost: return fail(.connectionLost, nil)
        case let .remoteDecision(approve): return approve ? same(s) : fail(.declinedRemote, "PAIRING_REFUSED")
        case let .localDecision(approve): return approve ? same(s) : fail(.declinedLocal, nil, before: [.sendDecision(approve: false, reveal: nil)])
        default: return same(s)
        }
    }

    private func writing(_ t: [UInt8], _ e: SEvent, _ s: SState) -> SStep {
        switch e {
        case .rowDurable: return SStep(state: .done, effects: [.sendAck(transcript: t), .done])
        case .rowWriteFailed: return fail(.writeFailed, nil)
        default: return same(s)
        }
    }
}
