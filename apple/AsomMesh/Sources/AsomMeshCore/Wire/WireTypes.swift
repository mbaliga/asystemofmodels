// asom-mesh/1 wire constants (LAB_SPEC 7.1, 7.2). A Swift port of core/mesh .../wire/Types.kt, written for the requester role.
// Portable: no Foundation, no Network.framework.

/// The closed mesh error codes. `unknown` exists only so that a received code outside the closed set can be stored; it is never emitted.
public enum MeshError: String, Sendable, CaseIterable {
    case peerNotPaired = "PEER_NOT_PAIRED"
    case scopeDenied = "SCOPE_DENIED"
    case protocolError = "PROTOCOL_ERROR"
    case versionUnsupported = "VERSION_UNSUPPORTED"
    case frameTooLarge = "FRAME_TOO_LARGE"
    case duplicateAttempt = "DUPLICATE_ATTEMPT"
    case clockSkew = "CLOCK_SKEW"
    case modelNotOffered = "MODEL_NOT_OFFERED"
    case peerBusy = "PEER_BUSY"
    case peerUnavailable = "PEER_UNAVAILABLE"
    case manifestUnavailable = "MANIFEST_UNAVAILABLE"
    case pairingWindowClosed = "PAIRING_WINDOW_CLOSED"
    case pairingProofInvalid = "PAIRING_PROOF_INVALID"
    case pairingRefused = "PAIRING_REFUSED"
    case unknown = "UNKNOWN"

    /// An unknown code is handled as `PROTOCOL_ERROR` (LAB_SPEC 7.2).
    public var handledAs: MeshError { self == .unknown ? .protocolError : self }

    public static func fromWire(_ code: String) -> MeshError {
        if let e = MeshError(rawValue: code), e != .unknown { return e }
        return .unknown
    }
}

/// The TLS roles: the client dials, the server listens. A decoder is told the role of the node that RECEIVES the bytes.
public enum PeerRole: Sendable { case tlsClient, tlsServer }

/// A pairing-mode connection accepts only `PAIR_*` frames (and `ERROR`); any other type is a protocol error.
public enum ConnMode: Sendable { case established, pairing }

public enum FrameDirection: Sendable { case clientToServer, serverToClient, both }

public enum StreamRule: Sendable { case zero, odd, any, pairingOne }

public enum PayloadClass: Sendable { case json, rawBody, rawChunk }

public struct FrameSpec: Sendable {
    public let type: Int
    public let name: String
    public let direction: FrameDirection
    public let stream: StreamRule
    public let payload: PayloadClass
}

public enum WireLimits {
    public static let headerBytes = 9
    public static let minLength: Int64 = 5
    public static let maxLength: Int64 = 16_777_221
    public static let maxPayload: Int64 = maxLength - minLength
    public static let jsonPayloadMax: Int64 = 1_048_576
    public static let inferBodyMax: Int64 = 8_388_608
    public static let maxStream: Int64 = 0xFFFF_FFFF

    public static func payloadLimit(_ spec: FrameSpec) -> Int64 {
        switch spec.payload {
        case .json: return jsonPayloadMax
        case .rawBody: return inferBodyMax
        case .rawChunk: return maxPayload
        }
    }
}

public enum FrameTypes {
    public static let hello = 0x01
    public static let helloAck = 0x02
    public static let goaway = 0x05
    public static let error = 0x06
    public static let inferOffer = 0x10
    public static let inferAccept = 0x11
    public static let inferDecline = 0x12
    public static let inferBody = 0x13
    public static let inferHead = 0x14
    public static let inferChunk = 0x15
    public static let inferEnd = 0x16
    public static let cancel = 0x17
    public static let stateReq = 0x20
    public static let state = 0x21
    public static let manifestReq = 0x22
    public static let manifest = 0x23
    public static let pairHello = 0x30
    public static let pairChallenge = 0x31
    public static let pairDecision = 0x32
    public static let pairCommit = 0x33
    public static let pairCommitAck = 0x34
    public static let revokeNotice = 0x40
    public static let extensionFirst = 0x80

    public static let specs: [Int: FrameSpec] = {
        let c2s = FrameDirection.clientToServer, s2c = FrameDirection.serverToClient
        let list: [FrameSpec] = [
            FrameSpec(type: hello, name: "HELLO", direction: c2s, stream: .zero, payload: .json),
            FrameSpec(type: helloAck, name: "HELLO_ACK", direction: s2c, stream: .zero, payload: .json),
            FrameSpec(type: goaway, name: "GOAWAY", direction: .both, stream: .zero, payload: .json),
            FrameSpec(type: error, name: "ERROR", direction: .both, stream: .any, payload: .json),
            FrameSpec(type: inferOffer, name: "INFER_OFFER", direction: c2s, stream: .odd, payload: .json),
            FrameSpec(type: inferAccept, name: "INFER_ACCEPT", direction: s2c, stream: .odd, payload: .json),
            FrameSpec(type: inferDecline, name: "INFER_DECLINE", direction: s2c, stream: .odd, payload: .json),
            FrameSpec(type: inferBody, name: "INFER_BODY", direction: c2s, stream: .odd, payload: .rawBody),
            FrameSpec(type: inferHead, name: "INFER_HEAD", direction: s2c, stream: .odd, payload: .json),
            FrameSpec(type: inferChunk, name: "INFER_CHUNK", direction: s2c, stream: .odd, payload: .rawChunk),
            FrameSpec(type: inferEnd, name: "INFER_END", direction: s2c, stream: .odd, payload: .json),
            FrameSpec(type: cancel, name: "CANCEL", direction: c2s, stream: .odd, payload: .json),
            FrameSpec(type: stateReq, name: "STATE_REQ", direction: c2s, stream: .odd, payload: .json),
            FrameSpec(type: state, name: "STATE", direction: s2c, stream: .odd, payload: .json),
            FrameSpec(type: manifestReq, name: "MANIFEST_REQ", direction: c2s, stream: .odd, payload: .json),
            FrameSpec(type: manifest, name: "MANIFEST", direction: s2c, stream: .odd, payload: .json),
            FrameSpec(type: pairHello, name: "PAIR_HELLO", direction: .both, stream: .pairingOne, payload: .json),
            FrameSpec(type: pairChallenge, name: "PAIR_CHALLENGE", direction: .both, stream: .pairingOne, payload: .json),
            FrameSpec(type: pairDecision, name: "PAIR_DECISION", direction: .both, stream: .pairingOne, payload: .json),
            FrameSpec(type: pairCommit, name: "PAIR_COMMIT", direction: .both, stream: .pairingOne, payload: .json),
            FrameSpec(type: pairCommitAck, name: "PAIR_COMMIT_ACK", direction: .both, stream: .pairingOne, payload: .json),
            FrameSpec(type: revokeNotice, name: "REVOKE_NOTICE", direction: .both, stream: .zero, payload: .json),
        ]
        return Dictionary(uniqueKeysWithValues: list.map { ($0.type, $0) })
    }()

    public static func isExtension(_ type: Int) -> Bool { (extensionFirst...0xFF).contains(type) }
    public static func isPair(_ type: Int) -> Bool { (pairHello...pairCommitAck).contains(type) }

    public static func nameOf(_ type: Int) -> String {
        if let s = specs[type] { return s.name }
        let h = String(type, radix: 16)
        return "0x" + (h.count < 2 ? "0" + h : h)
    }

    /// A type as vectors write it: a name (`HELLO`), a hex number (`0x80`) or a decimal number.
    public static func parse(_ text: String) -> Int? {
        if let s = specs.values.first(where: { $0.name == text }) { return s.type }
        if text.hasPrefix("0x") { return Int(text.dropFirst(2), radix: 16) }
        return Int(text)
    }
}

/// A refusal with a typed code and a stable reason string; the reason is a diagnostic and never carries peer-authored text.
public struct WireRefusal: Error, Sendable, Equatable {
    public let error: MeshError
    public let reason: String
    public init(_ error: MeshError, _ reason: String) {
        self.error = error
        self.reason = reason
    }
}

public enum Reason {
    public static let lengthBelowMin = "LENGTH_BELOW_MIN"
    public static let lengthAboveMax = "LENGTH_ABOVE_MAX"
    public static let unknownType = "UNKNOWN_TYPE"
    public static let modeRejectsType = "MODE_REJECTS_TYPE"
    public static let wrongDirection = "WRONG_DIRECTION"
    public static let payloadLimit = "PAYLOAD_LIMIT"
    public static let streamRule = "STREAM_RULE"
    public static let truncated = "TRUNCATED"
    public static let notAnObject = "NOT_AN_OBJECT"
    public static let extensionNotSent = "EXTENSION_NOT_SENT"
    public static let unknownNotEmittable = "UNKNOWN_NOT_EMITTABLE"
    public static let missingMember = "MISSING_MEMBER"
    public static let wrongType = "WRONG_TYPE"
    public static let unknownEnum = "UNKNOWN_ENUM"
    public static let outOfRange = "OUT_OF_RANGE"
    public static let badVersion = "BAD_VERSION"
    public static let nodeIdMismatch = "NODE_ID_MISMATCH"
    public static let noCommonVersion = "NO_COMMON_VERSION"
    public static let pairHookRefused = "PAIR_HOOK_REFUSED"
}
