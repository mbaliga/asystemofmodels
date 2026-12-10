// W06: the asom-mesh/1 frame codec and message layer. Kinds run here: frameEncode, messageEncode, frameDecode, messageDecode, negotiate, ackDecision.
// NOT implemented (server role, this lane never listens): helloDecision.
import AsomMeshCore
import Foundation

private func sha256Hex(_ b: [UInt8]) -> String { Hashes.hex(Hashes.sha256(b)) }

public struct W06: Family {
    public init() {}
    public let name = "W06"
    public let files = ["wire/W06-frames.json"]

    private static let jsonReasons: Set<String> = ["MALFORMED_JSON", "INVALID_UNICODE", "NON_INTEGER_NUMBER", "NUMBER_RANGE", "DUPLICATE_KEY", "TRAILING_DATA", Reason.notAnObject]

    public func observe(_ v: Vector) throws -> Observed {
        switch v.kind {
        case "frameEncode": return try frameEncode(v)
        case "messageEncode": return try messageEncode(v)
        case "frameDecode": return try decode(v, typed: false)
        case "messageDecode": return try decode(v, typed: true)
        case "negotiate": return try negotiate(v)
        case "ackDecision": return try ackDecision(v)
        case "helloDecision": throw NotImplemented("server-role decision (Handshake.onHello): this lane is requester-only and never listens")
        default: throw LawViolation("unknown W06 kind \(v.kind)")
        }
    }

    private func refusal(_ e: WireRefusal) -> Observed { .reject(e.error.rawValue, detail: jo([("reason", js(e.reason))])) }

    private func receiver(_ v: Vector) throws -> PeerRole {
        switch try v.input.str("receiver") {
        case "server": return .tlsServer
        case "client": return .tlsClient
        default: throw LawViolation("unknown receiver")
        }
    }

    private func mode(_ v: Vector) throws -> ConnMode {
        switch v.input.strOrNil("mode") ?? "established" {
        case "established": return .established
        case "pairing": return .pairing
        default: throw LawViolation("unknown mode")
        }
    }

    // MARK: encoding

    private func encodeObservation(_ bytes: [UInt8], _ payloadJson: String?) -> Observed {
        var m: [(String, JValue)] = [("appBytes", ji(bytes.count)), ("frameSha256", js(sha256Hex(bytes)))]
        if bytes.count <= 1024 { m.append(("hex", js(Hashes.hex(bytes)))) }
        if let p = payloadJson { m.append(("payload", js(p))) }
        return .ok(jo(m))
    }

    private func roundTrip(_ bytes: [UInt8], _ frame: RawFrame, _ msg: Message?) throws {
        let spec = FrameTypes.specs[frame.type]!
        let rx: PeerRole = spec.direction == .serverToClient ? .tlsClient : .tlsServer
        let md: ConnMode = FrameTypes.isPair(frame.type) ? .pairing : .established
        let back = decodeAll(bytes, rx, md, nil)
        guard back.events.count == 1, case let .frame(f) = back.events[0] else { throw LawViolation("an encoded frame did not decode to exactly one frame") }
        if f != frame { throw LawViolation("an encoded frame did not decode to itself") }
        if let m = msg {
            guard case let .ok(parsed) = MessageCodec.parse(f) else { throw LawViolation("an encoded message did not parse back") }
            if parsed != m { throw LawViolation("an encoded message did not parse back to itself") }
        }
    }

    private func frameEncode(_ v: Vector) throws -> Observed {
        guard let type = FrameTypes.parse(try v.input.str("type")) else { throw LawViolation("bad type") }
        let frame = RawFrame(type: type, stream: try v.input.int("stream"), payload: try expandBytes(try v.input.arr("payload")))
        let bytes: [UInt8]
        do { bytes = try FrameEncoder.encode(frame) } catch let e as WireRefusal { return refusal(e) }
        try roundTrip(bytes, frame, nil)
        return encodeObservation(bytes, nil)
    }

    private func messageEncode(_ v: Vector) throws -> Observed {
        guard let type = FrameTypes.parse(try v.input.str("type")) else { throw LawViolation("bad type") }
        let stream = try v.input.int("stream")
        do {
            let msg: Message
            if let members = v.input.member("members") {
                msg = try MessageCodec.fromMembers(type, members)
            } else {
                let payload = try expandBytes(try v.input.arr("payload"))
                if type == FrameTypes.inferBody { msg = .inferBody(payload) }
                else if type == FrameTypes.inferChunk { msg = .inferChunk(payload) }
                else if FrameTypes.isPair(type) { msg = .pair(type: type, payload: payload) }
                else { throw LawViolation("a payload-only messageEncode vector must be a raw or PAIR type") }
            }
            let frame = try MessageCodec.frame(msg, stream: stream)
            let bytes = try FrameEncoder.encode(frame)
            try roundTrip(bytes, frame, msg)
            var json: String?
            switch msg {
            case .inferBody, .inferChunk, .pair: json = nil
            case .state: json = String(decoding: frame.payload, as: UTF8.self)
            default:
                json = String(decoding: frame.payload, as: UTF8.self)
                guard case let .success(parsed) = StrictJSON.parse(frame.payload), String(decoding: try JCS.serialize(parsed), as: UTF8.self) == json else {
                    throw LawViolation("the producer did not emit JCS")
                }
            }
            return encodeObservation(bytes, json)
        } catch let e as WireRefusal {
            return refusal(e)
        }
    }

    // MARK: decoding

    struct Decoded { var events: [Inbound]; var fed: Int64; var app: Int64; var pending: Int64; var discarded: Int64 }

    func decodeAll(_ bytes: [UInt8], _ rx: PeerRole, _ md: ConnMode, _ chunks: [Int]?) -> Decoded {
        let d = FrameDecoder(receiver: rx, mode: md)
        var out: [Inbound] = []
        if let chunks {
            var at = 0
            for n in chunks {
                out += d.feed(bytes, from: at, count: n)
                at += n
            }
            precondition(at == bytes.count)
        } else {
            out += d.feed(bytes)
        }
        if let f = d.finish() { out.append(f) }
        return Decoded(events: out, fed: d.totalFed, app: d.appBytesDelivered, pending: d.pendingBytes, discarded: d.discardedAfterClose)
    }

    private func sameEvents(_ a: [Inbound], _ b: [Inbound]) -> Bool {
        guard a.count == b.count else { return false }
        for (x, y) in zip(a, b) {
            switch (x, y) {
            case let (.frame(f), .frame(g)): if f != g { return false }
            case let (.extIgnored(t1, s1, a1), .extIgnored(t2, s2, a2)): if t1 != t2 || s1 != s2 || a1 != a2 { return false }
            case let (.failure(e1, r1, c1), .failure(e2, r2, c2)): if e1 != e2 || r1 != r2 || c1 != c2 { return false }
            default: return false
            }
        }
        return true
    }

    private func chunkings(_ n: Int) -> [[Int]] {
        if n == 0 { return [[]] }
        if n <= 4096 {
            var out: [[Int]] = []
            for k in 0...n { out.append([k, n - k]) }
            out.append([Int](repeating: 1, count: n))
            return out
        }
        let head = [Int](repeating: 1, count: 64)
        var left = n - 64
        var body: [Int] = []
        while left > 0 {
            let c = min(left, 4093)
            body.append(c)
            left -= c
        }
        return [head + body]
    }

    private func decode(_ v: Vector, typed: Bool) throws -> Observed {
        let bytes = try expandBytes(try v.input.arr("bytes"))
        let rx = try receiver(v), md = try mode(v)
        let whole = decodeAll(bytes, rx, md, nil)
        if whole.fed != whole.app + whole.pending + whole.discarded { throw LawViolation("byte accounting broke") }
        for c in chunkings(bytes.count) {
            let split = decodeAll(bytes, rx, md, c)
            if !sameEvents(whole.events, split.events) { throw LawViolation("the decoder's events depend on the chunking") }
            if split.app != whole.app || split.pending != whole.pending || split.discarded != whole.discarded { throw LawViolation("the decoder's byte accounting depends on the chunking") }
        }
        var events: [JValue] = []
        for ev in whole.events {
            switch ev {
            case let .extIgnored(type, stream, appBytes):
                events.append(jo([("kind", js("EXT_IGNORED")), ("type", ji(type)), ("stream", jl(stream)), ("appBytes", jl(appBytes))]))
            case let .frame(f):
                if !typed {
                    events.append(jo([("kind", js("FRAME")), ("type", js(FrameTypes.nameOf(f.type))), ("stream", jl(f.stream)), ("appBytes", jl(f.appBytes)),
                                      ("payloadLen", ji(f.payload.count)), ("payloadSha256", js(sha256Hex(f.payload)))]))
                } else {
                    switch MessageCodec.parse(f) {
                    case let .reject(err, reason):
                        return .reject(err.rawValue, detail: jo([("reason", js(reason)), ("framesBefore", ji(events.count)), ("consumed", jl(f.appBytes))]))
                    case let .ok(msg):
                        events.append(try messageEvent(f, msg))
                    }
                }
            case let .failure(err, reason, consumed):
                return .reject(err.rawValue, detail: jo([("reason", js(reason)), ("framesBefore", ji(events.count)), ("consumed", jl(consumed))]))
            }
        }
        return .ok(jo([("events", .array(events))]))
    }

    private func messageEvent(_ f: RawFrame, _ msg: Message) throws -> JValue {
        var m: [(String, JValue)] = [("kind", js("MESSAGE")), ("type", js(FrameTypes.nameOf(f.type))), ("stream", jl(f.stream)), ("appBytes", jl(f.appBytes))]
        switch msg {
        case .inferBody, .inferChunk, .pair:
            m += [("payloadLen", ji(f.payload.count)), ("payloadSha256", js(sha256Hex(f.payload)))]
        case let .manifest(b):
            guard case let .success(parsed) = StrictJSON.parse(b) else { throw LawViolation("manifest container re-parse") }
            m.append(("normal", js(String(decoding: try JCS.serialize(parsed), as: UTF8.self))))
        case let .error(e):
            // A received ERROR with a `message` member must not keep that text anywhere (design T15): the typed value has no member for it.
            m.append(("normal", js(String(decoding: try JCS.serialize(try MessageCodec.members(.error(e), renderUnknown: true)), as: UTF8.self))))
        default:
            m.append(("normal", js(String(decoding: try JCS.serialize(try MessageCodec.members(msg, renderUnknown: true)), as: UTF8.self))))
        }
        return jo(m)
    }

    // MARK: negotiation

    private func range(_ o: JValue?) throws -> VersionRange {
        guard let o else { throw LawViolation("range") }
        return VersionRange(minV: Int(try o.int("minV")), maxV: Int(try o.int("maxV")))
    }

    private func negotiate(_ v: Vector) throws -> Observed {
        guard let n = VersionRule.negotiate(try range(v.input.member("local")), try range(v.input.member("peer"))) else { return .reject("VERSION_UNSUPPORTED") }
        return .ok(jo([("v", ji(n))]))
    }

    private func ackDecision(_ v: Vector) throws -> Observed {
        guard let ackMembers = v.input.member("ack") else { throw LawViolation("ack") }
        let ack: HelloAck
        do {
            guard case let .helloAck(a) = try MessageCodec.fromMembers(FrameTypes.helloAck, ackMembers) else { throw LawViolation("not an ack") }
            ack = a
        } catch let e as WireRefusal { return .reject(e.error.rawValue) }
        let feats = Set(try v.input.strings("localFeatures").compactMap { Feature(rawValue: $0) })
        switch Handshake.onAck(local: try range(v.input.member("local")), localFeatures: feats, ack: ack, tlsPeerNodeId: try v.input.str("tlsNodeId")) {
        case let .refuse(code): return .reject(code.rawValue)
        case let .established(ver, granted, limits, features):
            return .ok(jo([("v", ji(ver)), ("granted", jstrings(granted.map(\.rawValue).sorted())),
                           ("limits", jo([("idleUnloadMs", jl(limits.idleUnloadMs)), ("maxBodyBytes", jl(limits.maxBodyBytes)), ("maxConcurrent", jl(limits.maxConcurrent)),
                                          ("maxTokens", jl(limits.maxTokens)), ("rpm", jl(limits.rpm))])),
                           ("features", jstrings(features.map(\.rawValue).sorted()))]))
        }
    }
}
