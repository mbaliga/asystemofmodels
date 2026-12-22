// The asom-mesh/1 frame codec (LAB_SPEC 7.1): length:u32be type:u8 stream:u32be payload.

public struct RawFrame: Sendable, Equatable {
    public let type: Int
    public let stream: Int64
    public let payload: [UInt8]

    public init(type: Int, stream: Int64, payload: [UInt8]) {
        precondition((0...0xFF).contains(type), "type is one octet")
        precondition((0...WireLimits.maxStream).contains(stream), "stream is a u32")
        self.type = type
        self.stream = stream
        self.payload = payload
    }

    /// What ledger rows count: 9 header bytes plus the payload.
    public var appBytes: Int64 { Int64(WireLimits.headerBytes) + Int64(payload.count) }
}

func streamAllowed(_ rule: StreamRule, _ stream: Int64) -> Bool {
    switch rule {
    case .zero: return stream == 0
    case .odd: return stream & 1 == 1
    case .any: return true
    case .pairingOne: return stream == 1
    }
}

/// The producer side: a mesh-1 sender never emits an unknown type or an extension, and never a frame its own decoder would refuse.
public enum FrameEncoder {
    public static func encode(_ frame: RawFrame) throws -> [UInt8] {
        if FrameTypes.isExtension(frame.type) { throw WireRefusal(.protocolError, Reason.extensionNotSent) }
        guard let spec = FrameTypes.specs[frame.type] else { throw WireRefusal(.protocolError, Reason.unknownType) }
        if !streamAllowed(spec.stream, frame.stream) { throw WireRefusal(.protocolError, Reason.streamRule) }
        if Int64(frame.payload.count) > WireLimits.payloadLimit(spec) { throw WireRefusal(.frameTooLarge, Reason.payloadLimit) }
        if spec.payload == .json {
            switch StrictJSON.parse(frame.payload) {
            case let .failure(code): throw WireRefusal(.protocolError, code.rawValue)
            case let .success(v): if !v.isObject { throw WireRefusal(.protocolError, Reason.notAnObject) }
            }
        }
        let length = UInt32(WireLimits.minLength + Int64(frame.payload.count))
        var out: [UInt8] = []
        out.reserveCapacity(4 + Int(length))
        putU32(&out, UInt32(length))
        out.append(UInt8(frame.type))
        putU32(&out, UInt32(frame.stream))
        out.append(contentsOf: frame.payload)
        return out
    }

    private static func putU32(_ out: inout [UInt8], _ v: UInt32) {
        out.append(UInt8(truncatingIfNeeded: v >> 24))
        out.append(UInt8(truncatingIfNeeded: v >> 16))
        out.append(UInt8(truncatingIfNeeded: v >> 8))
        out.append(UInt8(truncatingIfNeeded: v))
    }
}

public enum Inbound: Sendable {
    /// A complete, structurally valid frame. For a JSON-class type the payload is already known to be one strict JSON object.
    case frame(RawFrame)
    /// A frame of type 0x80..0xFF, skipped without being stored. The session layer writes the CONTROL row `EXT_IGNORED` for it.
    case extIgnored(type: Int, stream: Int64, appBytes: Int64)
    /// The first and only failure of a decoder: send `ERROR [error]` (when the connection can still carry it) and close.
    case failure(error: MeshError, reason: String, consumed: Int64)
}

/// The incremental frame decoder. Feed arbitrary chunks, down to one byte at a time: the events and the failure are the same for every chunking.
/// Byte accounting is exact: `totalFed == appBytesDelivered + pendingBytes + discardedAfterClose`.
public final class FrameDecoder {
    private enum Phase { case header, payload, skip, closed }

    public let receiver: PeerRole
    public let mode: ConnMode
    private var head = [UInt8](repeating: 0, count: WireLimits.headerBytes)
    private var headFill = 0
    private var lengthTypeDone = false
    private var phase = Phase.header
    private var length: Int64 = 0
    private var type = 0
    private var stream: Int64 = 0
    private var spec: FrameSpec?
    private var payload: [UInt8] = []
    private var payloadLen: Int64 = 0
    private var skipped: Int64 = 0
    private var consumed: Int64 = 0

    public private(set) var totalFed: Int64 = 0
    public private(set) var appBytesDelivered: Int64 = 0
    public private(set) var discardedAfterClose: Int64 = 0

    public init(receiver: PeerRole, mode: ConnMode = .established) {
        self.receiver = receiver
        self.mode = mode
    }

    public var closed: Bool { phase == .closed }
    public var pendingBytes: Int64 { consumed }

    public func feed(_ chunk: [UInt8]) -> [Inbound] { feed(chunk, from: 0, count: chunk.count) }

    public func feed(_ chunk: [UInt8], from off: Int, count len: Int) -> [Inbound] {
        precondition(off >= 0 && len >= 0 && off + len <= chunk.count)
        totalFed += Int64(len)
        if phase == .closed {
            discardedAfterClose += Int64(len)
            return []
        }
        var out: [Inbound] = []
        var i = off
        let end = off + len
        while i < end {
            switch phase {
            case .header:
                let target = lengthTypeDone ? WireLimits.headerBytes : 5
                let take = min(end - i, target - headFill)
                for k in 0..<take { head[headFill + k] = chunk[i + k] }
                headFill += take
                consumed += Int64(take)
                i += take
                if headFill == target {
                    let failure = lengthTypeDone ? evaluateStream(&out) : evaluateLengthAndType()
                    if let f = failure { return close(&out, f, end - i) }
                }
            case .payload:
                let take = Int(min(Int64(end - i), payloadLen - Int64(payload.count)))
                payload.append(contentsOf: chunk[i..<(i + take)])
                consumed += Int64(take)
                i += take
                if Int64(payload.count) == payloadLen {
                    if let f = completePayload(&out) { return close(&out, f, end - i) }
                }
            case .skip:
                let take = Int(min(Int64(end - i), payloadLen - skipped))
                skipped += Int64(take)
                consumed += Int64(take)
                i += take
                if skipped == payloadLen { completeExtension(&out) }
            case .closed:
                preconditionFailure("unreachable")
            }
        }
        return out
    }

    /// Signals the end of the byte stream. A partly received frame is a failure; nothing is ever delivered truncated.
    public func finish() -> Inbound? {
        if phase == .closed || consumed == 0 { return nil }
        phase = .closed
        return .failure(error: .protocolError, reason: Reason.truncated, consumed: consumed)
    }

    private func close(_ out: inout [Inbound], _ failure: Inbound, _ remainder: Int) -> [Inbound] {
        phase = .closed
        discardedAfterClose += Int64(remainder)
        out.append(failure)
        return out
    }

    private func fail(_ e: MeshError, _ r: String) -> Inbound { .failure(error: e, reason: r, consumed: consumed) }

    private func evaluateLengthAndType() -> Inbound? {
        lengthTypeDone = true
        length = readU32(0)
        type = Int(head[4])
        if length < WireLimits.minLength { return fail(.frameTooLarge, Reason.lengthBelowMin) }
        if length > WireLimits.maxLength { return fail(.frameTooLarge, Reason.lengthAboveMax) }
        payloadLen = length - WireLimits.minLength
        if FrameTypes.isExtension(type) {
            spec = nil
            return nil
        }
        guard let s = FrameTypes.specs[type] else { return fail(.protocolError, Reason.unknownType) }
        let modeOk: Bool
        switch mode {
        case .established: modeOk = !FrameTypes.isPair(type)
        case .pairing: modeOk = FrameTypes.isPair(type) || type == FrameTypes.error
        }
        if !modeOk { return fail(.protocolError, Reason.modeRejectsType) }
        let directionOk: Bool
        switch s.direction {
        case .both: directionOk = true
        case .clientToServer: directionOk = receiver == .tlsServer
        case .serverToClient: directionOk = receiver == .tlsClient
        }
        if !directionOk { return fail(.protocolError, Reason.wrongDirection) }
        if payloadLen > WireLimits.payloadLimit(s) { return fail(.frameTooLarge, Reason.payloadLimit) }
        spec = s
        return nil
    }

    private func evaluateStream(_ out: inout [Inbound]) -> Inbound? {
        stream = readU32(5)
        guard let s = spec else {
            phase = .skip
            skipped = 0
            if payloadLen == 0 { completeExtension(&out) }
            return nil
        }
        if !streamAllowed(s.stream, stream) { return fail(.protocolError, Reason.streamRule) }
        phase = .payload
        payload = []
        payload.reserveCapacity(Int(min(payloadLen, 8192)))
        return payloadLen == 0 ? completePayload(&out) : nil
    }

    private func completePayload(_ out: inout [Inbound]) -> Inbound? {
        guard let s = spec else { return nil }
        if s.payload == .json {
            switch StrictJSON.parse(payload) {
            case let .failure(code): return fail(.protocolError, code.rawValue)
            case let .success(v): if !v.isObject { return fail(.protocolError, Reason.notAnObject) }
            }
        }
        let frame = RawFrame(type: type, stream: stream, payload: payload)
        out.append(.frame(frame))
        appBytesDelivered += frame.appBytes
        nextFrame()
        return nil
    }

    private func completeExtension(_ out: inout [Inbound]) {
        let app = Int64(WireLimits.headerBytes) + payloadLen
        out.append(.extIgnored(type: type, stream: stream, appBytes: app))
        appBytesDelivered += app
        nextFrame()
    }

    private func nextFrame() {
        headFill = 0
        lengthTypeDone = false
        phase = .header
        payload = []
        skipped = 0
        consumed = 0
        spec = nil
    }

    private func readU32(_ at: Int) -> Int64 {
        (Int64(head[at]) << 24) | (Int64(head[at + 1]) << 16) | (Int64(head[at + 2]) << 8) | Int64(head[at + 3])
    }
}
