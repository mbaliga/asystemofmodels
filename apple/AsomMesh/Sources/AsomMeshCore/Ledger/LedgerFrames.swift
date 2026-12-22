// Which rows a frame produces (LAB_SPEC 7.6; the table of docs/s3/CONTRACT_S3.md).

public enum LedgerClass: Sendable {
    /// One CONTROL row per frame on each node.
    case control
    /// `MANIFEST_SENT` on the sender, `MANIFEST_RECEIVED` on the receiver.
    case manifest
    case pairing
    case revocation
    /// Covered by the attempt's intent and outcome rows, not by per-frame rows.
    case attempt
    /// An ignorable extension frame (type 0x80..0xFF): received only, CONTROL `EXT_IGNORED`.
    case ext
}

public enum FrameKind: String, Sendable, CaseIterable {
    case HELLO, HELLO_ACK, GOAWAY, ERROR, INFER_OFFER, INFER_ACCEPT, INFER_DECLINE, INFER_BODY, INFER_HEAD, INFER_CHUNK, INFER_END, CANCEL
    case STATE_REQ, STATE, MANIFEST_REQ, MANIFEST, PAIR_HELLO, PAIR_CHALLENGE, PAIR_DECISION, PAIR_COMMIT, PAIR_COMMIT_ACK, REVOKE_NOTICE, EXTENSION

    public var cls: LedgerClass {
        switch self {
        case .HELLO, .HELLO_ACK, .GOAWAY, .ERROR, .STATE_REQ, .STATE, .MANIFEST_REQ: return .control
        case .INFER_OFFER, .INFER_ACCEPT, .INFER_DECLINE, .INFER_BODY, .INFER_HEAD, .INFER_CHUNK, .INFER_END, .CANCEL: return .attempt
        case .MANIFEST: return .manifest
        case .PAIR_HELLO, .PAIR_CHALLENGE, .PAIR_DECISION, .PAIR_COMMIT, .PAIR_COMMIT_ACK: return .pairing
        case .REVOKE_NOTICE: return .revocation
        case .EXTENSION: return .ext
        }
    }

    /// An `ERROR` frame that carries an `attemptId` belongs to the attempt, not to the control plane.
    public func classFor(attemptId: String?) -> LedgerClass { (self == .ERROR && attemptId != nil) ? .attempt : cls }
}

/// A frame as the ledger sees it. There is deliberately NO request id member: no frame has a field for it (law L-L7).
public struct LedgerFrame: Sendable, Equatable {
    public let kind: FrameKind
    public let payloadLen: Int
    public let stream: Int
    public let attemptId: String?
    public let code: String?
    public var joinId: String?

    public init(kind: FrameKind, payloadLen: Int, stream: Int = 0, attemptId: String? = nil, code: String? = nil, joinId: String? = nil) {
        precondition(payloadLen >= 0, "negative payload")
        self.kind = kind; self.payloadLen = payloadLen; self.stream = stream; self.attemptId = attemptId; self.code = code; self.joinId = joinId
    }

    /// Application bytes of a frame: the 9-byte header (length, type, stream) plus the payload (LAB_SPEC 7.1).
    public var appBytes: Int64 { 9 + Int64(payloadLen) }
    public var ledgerClass: LedgerClass { kind.classFor(attemptId: attemptId) }
}

/// The closed sets a CONTROL row's `meshCode` may draw from. `ERROR` and `GOAWAY` codes arrive from the peer, so the row writer stores a member of
/// these sets or the fallback, never the received text.
public enum ClosedCodes {
    public static let unknownError = "UNKNOWN"
    public static let unknownReason = "unknown"
    public static let meshErrors: Set<String> = Set(MeshError.allCases.map(\.rawValue))
    public static let goawayReasons: Set<String> = Set(GoAwayReason.allCases.map(\.rawValue) + [unknownReason])
    private static let frameNames: Set<String> = ["HELLO", "HELLO_ACK", "STATE_REQ", "STATE", "MANIFEST_REQ", "EXT_IGNORED"]

    public static func errorCode(_ raw: String?) -> String { (raw != nil && meshErrors.contains(raw!)) ? raw! : unknownError }
    public static func goawayReason(_ raw: String?) -> String { (raw != nil && goawayReasons.contains(raw!)) ? raw! : unknownReason }

    public static func isControlCode(_ code: String?) -> Bool {
        guard let code else { return false }
        if frameNames.contains(code) { return true }
        if code.hasPrefix("ERROR:") { return meshErrors.contains(String(code.dropFirst(6))) }
        if code.hasPrefix("GOAWAY:") { return goawayReasons.contains(String(code.dropFirst(7))) }
        return false
    }
}

public struct RowShape: Sendable { public let meshKind: MeshKind; public let meshCode: String }

public enum FrameRows {
    /// The per-frame row's shape, or nil for attempt frames (covered by attempt rows).
    public static func shape(_ f: LedgerFrame, sent: Bool) -> RowShape? {
        switch f.ledgerClass {
        case .attempt: return nil
        case .ext:
            precondition(!sent, "mesh-1 senders never send an extension frame")
            return RowShape(meshKind: .control, meshCode: "EXT_IGNORED")
        case .control:
            switch f.kind {
            case .ERROR: return RowShape(meshKind: .control, meshCode: "ERROR:" + ClosedCodes.errorCode(f.code))
            case .GOAWAY: return RowShape(meshKind: .control, meshCode: "GOAWAY:" + ClosedCodes.goawayReason(f.code))
            default: return RowShape(meshKind: .control, meshCode: f.kind.rawValue)
            }
        case .manifest: return sent ? RowShape(meshKind: .manifestSent, meshCode: "MANIFEST") : RowShape(meshKind: .manifestReceived, meshCode: f.code ?? "unverified")
        case .pairing: return RowShape(meshKind: .pairing, meshCode: f.kind.rawValue)
        case .revocation: return RowShape(meshKind: .revocation, meshCode: "REVOKE_NOTICE")
        }
    }
}

public enum Overhead {
    /// 5-byte record header, 1-byte inner content type, 16-byte AEAD tag [F51].
    public static let tlsRecordOverhead: Int64 = 22
    /// Largest TLS 1.3 plaintext per record (2^14).
    public static let maxPlaintext: Int64 = 16_384
    /// PROVISIONAL, used only for ESTIMATED overhead (8,192 bytes per session, not per direction).
    public static let handshakeEstimatePerSession: Int64 = 8_192

    /// Per-stack record arithmetic of the ESTIMATED form. Nobody has measured Network.framework's records, so this lane uses the RFC 8446 minimum, which is a
    /// lower bound and says so (`overheadBasis: estimated`).
    public static let uncalibratedRecordExpansion: Int64 = tlsRecordOverhead

    static func ceilDiv(_ a: Int64, _ b: Int64) -> Int64 { (a + b - 1) / b }

    /// The ESTIMATED form per flush: `R x ceilDiv(appBytesOfFlush, Lmax)`.
    public static func estimatedRecords(_ flushAppBytes: [Int64]) -> Int64 { flushAppBytes.reduce(0) { $0 + uncalibratedRecordExpansion * ceilDiv($1, maxPlaintext) } }
}
