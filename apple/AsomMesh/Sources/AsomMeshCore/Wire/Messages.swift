// Typed messages of LAB_SPEC 7.2 (requester subset plus the frames a requester must be able to refuse).

public protocol WireEnum: RawRepresentable, CaseIterable, Sendable where RawValue == String {}

public enum Via: String, WireEnum { case lan, overlay }
public enum KeyTier: String, WireEnum {
    case strongbox, tee, secureEnclave = "secure-enclave", tpm, osKeystore = "os-keystore", file
}
public enum Platform: String, WireEnum {
    case android, ios, ipados, macos, linux, windows, ubuntuTouch = "ubuntu-touch"
}
public enum Feature: String, WireEnum { case inferOffer = "infer.offer", manifest, state }
public enum Scope: String, WireEnum { case infer, manifest, state }
public enum GoAwayReason: String, WireEnum {
    case revoked, suspended, shutdown, networkChange = "network-change", idle, maxAge = "max-age"
}
public enum InferOp: String, WireEnum { case chat, completions, embeddings }
public enum DeclineWire: String, WireEnum {
    case peerBusy = "PEER_BUSY", peerUnavailable = "PEER_UNAVAILABLE", modelNotOffered = "MODEL_NOT_OFFERED", scopeDenied = "SCOPE_DENIED", duplicateAttempt = "DUPLICATE_ATTEMPT"
}
public enum Terminal: String, WireEnum { case done, cancelled, interrupted, oom, error }
public enum CancelReason: String, WireEnum {
    case clientGone = "client-gone", deadline, policyChanged = "policy-changed", superseded
}
public enum LenderFsm: String, WireEnum { case off = "OFF", armed = "ARMED", serving = "SERVING", draining = "DRAINING" }
public enum LenderGovernor: String, WireEnum { case run = "RUN", queue = "QUEUE", hold = "HOLD" }

public struct Endpoint: Sendable, Equatable, Hashable {
    public let addr: String
    public let port: Int
    public let via: Via
    public init(addr: String, port: Int, via: Via) throws {
        guard IpLiteral.isValid(addr), (1...65535).contains(port) else { throw bad(Reason.outOfRange) }
        self.addr = addr
        self.port = port
        self.via = via
    }
}

/// The `st` digest of `HELLO_ACK`, `INFER_ACCEPT`, `INFER_DECLINE` and `INFER_END`.
public struct St: Sendable, Equatable {
    public let fsm: LenderFsm
    public let gov: LenderGovernor
    public let qb: Int
    public let seq: Int64
    public let tb: Int
    public init(fsm: LenderFsm, gov: LenderGovernor, qb: Int, seq: Int64, tb: Int) throws {
        guard (0...2).contains(qb), (0...2).contains(tb), seq >= 1, Rules.isCount(seq) else { throw bad(Reason.outOfRange) }
        self.fsm = fsm
        self.gov = gov
        self.qb = qb
        self.seq = seq
        self.tb = tb
    }
}

public struct Limits: Sendable, Equatable {
    public let idleUnloadMs: Int64, maxBodyBytes: Int64, maxConcurrent: Int64, maxTokens: Int64, rpm: Int64
    public init(idleUnloadMs: Int64, maxBodyBytes: Int64, maxConcurrent: Int64, maxTokens: Int64, rpm: Int64) throws {
        guard [idleUnloadMs, maxBodyBytes, maxConcurrent, maxTokens, rpm].allSatisfy(Rules.isCount) else { throw bad(Reason.outOfRange) }
        self.idleUnloadMs = idleUnloadMs
        self.maxBodyBytes = maxBodyBytes
        self.maxConcurrent = maxConcurrent
        self.maxTokens = maxTokens
        self.rpm = rpm
    }
}

public struct VersionRange: Sendable, Equatable {
    public let minV: Int, maxV: Int
    public init(minV: Int, maxV: Int) {
        precondition(minV >= 1 && minV <= maxV && maxV <= 255, "a version range is 1 <= minV <= maxV <= 255")
        self.minV = minV
        self.maxV = maxV
    }
}

/// The version rule (LAB_SPEC 7.2): the highest `v` that lies in both ranges; none means `ERROR VERSION_UNSUPPORTED` and close.
public enum VersionRule {
    public static func negotiate(_ a: VersionRange, _ b: VersionRange) -> Int? {
        let hi = min(a.maxV, b.maxV), lo = max(a.minV, b.minV)
        return hi >= lo ? hi : nil
    }
}

/// A received `ERROR`, reduced to its closed code, an optional attempt and an optional retry hint. There is no member for peer-authored text (T15).
public struct PeerError: Sendable, Equatable {
    public let code: MeshError
    public let attemptId: String?
    public let retryAfterMs: Int64?
    public init(_ code: MeshError, attemptId: String? = nil, retryAfterMs: Int64? = nil) throws {
        if let a = attemptId, !Rules.isAttemptId(a) { throw bad(Reason.outOfRange) }
        if let r = retryAfterMs, !Rules.isCount(r) { throw bad(Reason.outOfRange) }
        self.code = code
        self.attemptId = attemptId
        self.retryAfterMs = retryAfterMs
    }
    public var effective: MeshError { code.handledAs }
}

public struct Hello: Sendable, Equatable {
    public let endpoints: [Endpoint]
    public let features: Set<Feature>
    public let keyTier: KeyTier
    public let minV: Int, maxV: Int
    public let name: String
    public let nodeId: String
    public let platform: Platform
    public let sessionNonce: String
    public let sw: String
    public let ts: Int64
    public let v: Int
    public init(endpoints: [Endpoint], features: Set<Feature>, keyTier: KeyTier, minV: Int, maxV: Int, name: String, nodeId: String, platform: Platform,
                sessionNonce: String, sw: String, ts: Int64, v: Int) throws {
        if endpoints.count > Rules.maxEndpoints { throw bad(Reason.outOfRange) }
        if minV < 1 || minV > 255 || maxV < minV || maxV > 255 { throw bad(Reason.outOfRange) }
        if v < minV || v > maxV { throw bad(Reason.badVersion) }
        if !Rules.isName(name) || !Rules.isNodeId(nodeId) || !Rules.isSessionNonce(sessionNonce) || !Rules.isSoftware(sw) || !Rules.isCount(ts) { throw bad(Reason.outOfRange) }
        self.endpoints = endpoints; self.features = features; self.keyTier = keyTier; self.minV = minV; self.maxV = maxV; self.name = name
        self.nodeId = nodeId; self.platform = platform; self.sessionNonce = sessionNonce; self.sw = sw; self.ts = ts; self.v = v
    }
    public var versions: VersionRange { VersionRange(minV: minV, maxV: maxV) }
}

public struct HelloAck: Sendable, Equatable {
    public let endpoints: [Endpoint]
    public let features: Set<Feature>
    public let granted: Set<Scope>
    public let limits: Limits
    public let nodeId: String
    public let st: St?
    public let ts: Int64
    public let v: Int
    public init(endpoints: [Endpoint], features: Set<Feature>, granted: Set<Scope>, limits: Limits, nodeId: String, st: St?, ts: Int64, v: Int) throws {
        if endpoints.count > Rules.maxEndpoints || v < 1 || v > 255 { throw bad(Reason.outOfRange) }
        if !Rules.isNodeId(nodeId) || !Rules.isCount(ts) { throw bad(Reason.outOfRange) }
        self.endpoints = endpoints; self.features = features; self.granted = granted; self.limits = limits; self.nodeId = nodeId; self.st = st; self.ts = ts; self.v = v
    }
}

public struct InferOffer: Sendable, Equatable {
    public let attemptId: String
    public let deadlineMs: Int64, estTokensIn: Int64, maxTokens: Int64
    public let model: String
    public let op: InferOp
    public let promptBytes: Int64
    public let stream: Bool
    public init(attemptId: String, deadlineMs: Int64, estTokensIn: Int64, maxTokens: Int64, model: String, op: InferOp, promptBytes: Int64, stream: Bool) throws {
        if !Rules.isAttemptId(attemptId) || !Rules.isModelId(model) { throw bad(Reason.outOfRange) }
        if ![deadlineMs, estTokensIn, maxTokens, promptBytes].allSatisfy(Rules.isCount) { throw bad(Reason.outOfRange) }
        self.attemptId = attemptId; self.deadlineMs = deadlineMs; self.estTokensIn = estTokensIn; self.maxTokens = maxTokens
        self.model = model; self.op = op; self.promptBytes = promptBytes; self.stream = stream
    }
}

public struct InferAccept: Sendable, Equatable {
    public let attemptId: String, fileSha256: String, servedModel: String
    public let st: St?
    public init(attemptId: String, fileSha256: String, servedModel: String, st: St? = nil) throws {
        if !Rules.isAttemptId(attemptId) || !Rules.isSha256Hex(fileSha256) || !Rules.isModelId(servedModel) { throw bad(Reason.outOfRange) }
        self.attemptId = attemptId; self.fileSha256 = fileSha256; self.servedModel = servedModel; self.st = st
    }
}

public struct InferDecline: Sendable, Equatable {
    public static let retryMin: Int64 = 5_000
    public static let retryMax: Int64 = 600_000
    public let attemptId: String
    public let code: DeclineWire
    public let retryAfterMs: Int64
    public let st: St?
    public init(attemptId: String, code: DeclineWire, retryAfterMs: Int64, st: St? = nil) throws {
        if !Rules.isAttemptId(attemptId) || retryAfterMs < InferDecline.retryMin || retryAfterMs > InferDecline.retryMax { throw bad(Reason.outOfRange) }
        self.attemptId = attemptId; self.code = code; self.retryAfterMs = retryAfterMs; self.st = st
    }
}

public struct InferHead: Sendable, Equatable {
    public let attemptId: String, servedModel: String
    public let status: Int
    public let engine = "local"
    public init(attemptId: String, servedModel: String, status: Int) throws {
        if !Rules.isAttemptId(attemptId) || !Rules.isModelId(servedModel) || !(100...599).contains(status) { throw bad(Reason.outOfRange) }
        self.attemptId = attemptId; self.servedModel = servedModel; self.status = status
    }
}

public struct InferEnd: Sendable, Equatable {
    public let attemptId: String
    public let status: Int
    public let terminal: Terminal
    public let st: St?
    public init(attemptId: String, status: Int, terminal: Terminal, st: St? = nil) throws {
        if !Rules.isAttemptId(attemptId) || !(100...599).contains(status) { throw bad(Reason.outOfRange) }
        self.attemptId = attemptId; self.status = status; self.terminal = terminal; self.st = st
    }
}

public struct Cancel: Sendable, Equatable {
    public let attemptId: String
    public let reason: CancelReason
    public init(attemptId: String, reason: CancelReason) throws {
        if !Rules.isAttemptId(attemptId) { throw bad(Reason.outOfRange) }
        self.attemptId = attemptId; self.reason = reason
    }
}

public struct ManifestReq: Sendable, Equatable {
    public let challenge: String
    public init(challenge: String) throws {
        if !Rules.isChallenge(challenge) { throw bad(Reason.outOfRange) }
        self.challenge = challenge
    }
}

public enum Message: Sendable, Equatable {
    case hello(Hello)
    case helloAck(HelloAck)
    case goaway(GoAwayReason)
    case error(PeerError)
    case inferOffer(InferOffer)
    case inferAccept(InferAccept)
    case inferDecline(InferDecline)
    case inferBody([UInt8])
    case inferHead(InferHead)
    case inferChunk([UInt8])
    case inferEnd(InferEnd)
    case cancel(Cancel)
    case stateReq
    /// `asom.state/1`: strict-JSON checked and kept as the parsed object. The requester does not interpret it in this package (W07 is NOT RUN, see docs/s3/APPLE_MESH.md).
    case state(JValue)
    case manifestReq(ManifestReq)
    /// The manifest container, strict JSON, otherwise opaque to the wire layer.
    case manifest([UInt8])
    case revokeNotice
    case pair(type: Int, payload: [UInt8])

    public var type: Int {
        switch self {
        case .hello: return FrameTypes.hello
        case .helloAck: return FrameTypes.helloAck
        case .goaway: return FrameTypes.goaway
        case .error: return FrameTypes.error
        case .inferOffer: return FrameTypes.inferOffer
        case .inferAccept: return FrameTypes.inferAccept
        case .inferDecline: return FrameTypes.inferDecline
        case .inferBody: return FrameTypes.inferBody
        case .inferHead: return FrameTypes.inferHead
        case .inferChunk: return FrameTypes.inferChunk
        case .inferEnd: return FrameTypes.inferEnd
        case .cancel: return FrameTypes.cancel
        case .stateReq: return FrameTypes.stateReq
        case .state: return FrameTypes.state
        case .manifestReq: return FrameTypes.manifestReq
        case .manifest: return FrameTypes.manifest
        case .revokeNotice: return FrameTypes.revokeNotice
        case let .pair(t, _): return t
        }
    }
}

/// The address test of trust.md 6.6 for locators learned from `HELLO` and `HELLO_ACK`. Decoding stays syntax-only; a host merges only what `eligibleOnly` returns.
public enum HelloEndpoints {
    public static func eligible(_ e: Endpoint, policy: AddressPolicy = .mesh) -> Bool {
        let item = e.addr.contains(":") ? "[\(e.addr)]:\(e.port)" : "\(e.addr):\(e.port)"
        guard let parsed = Endpoints.parse(item) else { return false }
        return Endpoints.eligible(parsed, policy: policy)
    }

    public static func eligibleOnly(_ list: [Endpoint], policy: AddressPolicy = .mesh) -> [Endpoint] { list.filter { eligible($0, policy: policy) } }
}
