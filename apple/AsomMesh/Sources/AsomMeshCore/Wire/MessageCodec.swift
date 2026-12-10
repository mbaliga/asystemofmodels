// Typed builders and STRICT parsers for every frame of LAB_SPEC 7.2. Producers emit JCS with integers only; receivers parse with the strict profile,
// do not require JCS, ignore unknown members and never store them.

public enum Parsed: Sendable {
    case ok(Message)
    case reject(MeshError, String)
}

private func obj(_ pairs: [(String, JValue)]) -> JValue { .object(pairs.map { JMember(name: $0.0, value: $0.1) }) }
private func int(_ v: Int) -> JValue { .int(Int64(v)) }

public enum MessageCodec {
    public static let proto = "asom-mesh/1"

    public static func frame(_ msg: Message, stream: Int64) throws -> RawFrame { RawFrame(type: msg.type, stream: stream, payload: try payload(msg)) }

    public static func encode(_ msg: Message, stream: Int64) throws -> [UInt8] { try FrameEncoder.encode(try frame(msg, stream: stream)) }

    public static func payload(_ msg: Message) throws -> [UInt8] {
        switch msg {
        case let .inferBody(b), let .inferChunk(b), let .manifest(b): return b
        case let .pair(_, p): return p
        case .state: return try serialize(try members(msg))
        default: return try serialize(try members(msg))
        }
    }

    private static func serialize(_ v: JValue) throws -> [UInt8] {
        do { return try JCS.serialize(v) } catch { throw bad(Reason.outOfRange) }
    }

    private static func featureArray(_ f: Set<Feature>) -> JValue { .array(f.map(\.rawValue).sorted().map { .string($0) }) }
    private static func endpointArray(_ l: [Endpoint]) -> JValue {
        .array(l.map { obj([("addr", .string($0.addr)), ("port", int($0.port)), ("via", .string($0.via.rawValue))]) })
    }
    private static func stMember(_ st: St?) -> [(String, JValue)] {
        guard let s = st else { return [] }
        return [("st", obj([("fsm", .string(s.fsm.rawValue)), ("gov", .string(s.gov.rawValue)), ("qb", int(s.qb)), ("seq", .int(s.seq)), ("tb", int(s.tb))]))]
    }

    /// The members of a JSON message. With `renderUnknown`, a stored `UNKNOWN` error code is shown as such (a diagnostic form; never put on the wire).
    public static func members(_ msg: Message, renderUnknown: Bool = false) throws -> JValue {
        switch msg {
        case let .hello(m):
            return obj([("endpoints", endpointArray(m.endpoints)), ("features", featureArray(m.features)), ("keyTier", .string(m.keyTier.rawValue)), ("maxV", int(m.maxV)),
                        ("minV", int(m.minV)), ("name", .string(m.name)), ("nodeId", .string(m.nodeId)), ("platform", .string(m.platform.rawValue)), ("proto", .string(proto)),
                        ("sessionNonce", .string(m.sessionNonce)), ("sw", .string(m.sw)), ("ts", .int(m.ts)), ("v", int(m.v))])
        case let .helloAck(m):
            let lim = obj([("idleUnloadMs", .int(m.limits.idleUnloadMs)), ("maxBodyBytes", .int(m.limits.maxBodyBytes)), ("maxConcurrent", .int(m.limits.maxConcurrent)),
                           ("maxTokens", .int(m.limits.maxTokens)), ("rpm", .int(m.limits.rpm))])
            return obj([("endpoints", endpointArray(m.endpoints)), ("features", featureArray(m.features)),
                        ("granted", .array(m.granted.map(\.rawValue).sorted().map { .string($0) })), ("limits", lim), ("nodeId", .string(m.nodeId))]
                + stMember(m.st) + [("ts", .int(m.ts)), ("v", int(m.v))])
        case let .goaway(r): return obj([("reason", .string(r.rawValue))])
        case let .error(e):
            if e.code == .unknown && !renderUnknown { throw bad(Reason.unknownNotEmittable) }
            var l: [(String, JValue)] = []
            if let a = e.attemptId { l.append(("attemptId", .string(a))) }
            l.append(("code", .string(e.code.rawValue)))
            if let r = e.retryAfterMs { l.append(("retryAfterMs", .int(r))) }
            return obj(l)
        case let .inferOffer(m):
            return obj([("attemptId", .string(m.attemptId)), ("deadlineMs", .int(m.deadlineMs)), ("estTokensIn", .int(m.estTokensIn)), ("maxTokens", .int(m.maxTokens)),
                        ("model", .string(m.model)), ("op", .string(m.op.rawValue)), ("promptBytes", .int(m.promptBytes)), ("stream", .bool(m.stream))])
        case let .inferAccept(m):
            return obj([("attemptId", .string(m.attemptId)), ("fileSha256", .string(m.fileSha256)), ("servedModel", .string(m.servedModel))] + stMember(m.st))
        case let .inferDecline(m):
            return obj([("attemptId", .string(m.attemptId)), ("code", .string(m.code.rawValue)), ("retryAfterMs", .int(m.retryAfterMs))] + stMember(m.st))
        case let .inferHead(m):
            return obj([("attemptId", .string(m.attemptId)), ("engine", .string(m.engine)), ("servedModel", .string(m.servedModel)), ("status", int(m.status))])
        case let .inferEnd(m):
            return obj([("attemptId", .string(m.attemptId))] + stMember(m.st) + [("status", int(m.status)), ("terminal", .string(m.terminal.rawValue))])
        case let .cancel(m): return obj([("attemptId", .string(m.attemptId)), ("reason", .string(m.reason.rawValue))])
        case .stateReq: return obj([("v", int(1))])
        case let .manifestReq(m): return obj([("challenge", .string(m.challenge)), ("v", int(1))])
        case .revokeNotice: return obj([("reason", .string("user")), ("v", int(1))])
        case let .state(d): return try StateParser.normalForm(d)
        case .inferBody, .inferChunk, .manifest, .pair: preconditionFailure("this message has no members")
        }
    }

    // MARK: parsing

    /// The strict parse of one frame. Never throws for peer input: a refusal is `.reject` with a typed code and a reason that carries no peer text.
    public static func parse(_ frame: RawFrame) -> Parsed {
        do { return .ok(try parseOrThrow(frame)) } catch let e as WireRefusal { return .reject(e.error, e.reason) } catch { return .reject(.protocolError, "INTERNAL") }
    }

    private static func parseOrThrow(_ frame: RawFrame) throws -> Message {
        guard let spec = FrameTypes.specs[frame.type] else { throw bad(Reason.unknownType) }
        if frame.type == FrameTypes.inferBody { return .inferBody(frame.payload) }
        if frame.type == FrameTypes.inferChunk { return .inferChunk(frame.payload) }
        let root: JValue
        switch StrictJSON.parse(frame.payload) {
        case let .failure(code): throw bad(code.rawValue)
        case let .success(v):
            guard v.isObject else { throw bad(Reason.notAnObject) }
            root = v
        }
        if FrameTypes.isPair(spec.type) { return .pair(type: spec.type, payload: frame.payload) }
        if spec.type == FrameTypes.state { return try parseState(root) }
        if spec.type == FrameTypes.manifest { return .manifest(try serialize(root)) }
        return try fromMembers(spec.type, root)
    }

    private static func parseState(_ root: JValue) throws -> Message {
        switch StateParser.parse(members: root) {
        case let .ok(d): return .state(d)
        case let .reject(code): throw bad(code)
        }
    }

    private static func toInt(_ v: Int64) throws -> Int {
        guard v >= Int64(Int32.min), v <= Int64(Int32.max) else { throw bad(Reason.outOfRange) }
        return Int(v)
    }

    public static func fromMembers(_ type: Int, _ root: JValue) throws -> Message {
        let r = Rd(root)
        switch type {
        case FrameTypes.hello:
            if try r.str("proto") != proto { throw bad(Reason.unknownEnum) }
            return .hello(try Hello(endpoints: r.endpoints("endpoints"), features: r.known("features", Feature.self),
                                    keyTier: r.enumValue("keyTier", KeyTier.self), minV: toInt(r.int("minV")), maxV: toInt(r.int("maxV")), name: r.str("name"),
                                    nodeId: r.str("nodeId"), platform: r.enumValue("platform", Platform.self), sessionNonce: r.str("sessionNonce"), sw: r.str("sw"),
                                    ts: r.int("ts"), v: toInt(r.int("v"))))
        case FrameTypes.helloAck:
            let eps = try r.endpoints("endpoints")
            let feats = try r.known("features", Feature.self)
            let granted = try r.known("granted", Scope.self)
            let l = try r.obj("limits")
            let limits = try Limits(idleUnloadMs: l.int("idleUnloadMs"), maxBodyBytes: l.int("maxBodyBytes"), maxConcurrent: l.int("maxConcurrent"), maxTokens: l.int("maxTokens"), rpm: l.int("rpm"))
            return .helloAck(try HelloAck(endpoints: eps, features: feats, granted: granted, limits: limits, nodeId: r.str("nodeId"), st: r.st(), ts: r.int("ts"), v: toInt(r.int("v"))))
        case FrameTypes.goaway: return .goaway(try r.enumValue("reason", GoAwayReason.self))
        case FrameTypes.error:
            let code = MeshError.fromWire(try r.str("code"))
            return .error(try PeerError(code, attemptId: r.strOrNil("attemptId"), retryAfterMs: r.intOrNil("retryAfterMs")))
        case FrameTypes.inferOffer:
            return .inferOffer(try InferOffer(attemptId: r.str("attemptId"), deadlineMs: r.int("deadlineMs"), estTokensIn: r.int("estTokensIn"), maxTokens: r.int("maxTokens"),
                                              model: r.str("model"), op: r.enumValue("op", InferOp.self), promptBytes: r.int("promptBytes"), stream: r.bool("stream")))
        case FrameTypes.inferAccept:
            return .inferAccept(try InferAccept(attemptId: r.str("attemptId"), fileSha256: r.str("fileSha256"), servedModel: r.str("servedModel"), st: r.st()))
        case FrameTypes.inferDecline:
            return .inferDecline(try InferDecline(attemptId: r.str("attemptId"), code: r.enumValue("code", DeclineWire.self), retryAfterMs: r.int("retryAfterMs"), st: r.st()))
        case FrameTypes.inferHead:
            if try r.str("engine") != "local" { throw bad(Reason.unknownEnum) }
            return .inferHead(try InferHead(attemptId: r.str("attemptId"), servedModel: r.str("servedModel"), status: toInt(r.int("status"))))
        case FrameTypes.inferEnd:
            return .inferEnd(try InferEnd(attemptId: r.str("attemptId"), status: toInt(r.int("status")), terminal: r.enumValue("terminal", Terminal.self), st: r.st()))
        case FrameTypes.cancel: return .cancel(try Cancel(attemptId: r.str("attemptId"), reason: r.enumValue("reason", CancelReason.self)))
        case FrameTypes.stateReq:
            try r.version()
            return .stateReq
        case FrameTypes.state: return try parseState(root)
        case FrameTypes.manifest: return .manifest(try serialize(root))
        case FrameTypes.manifestReq:
            let c = try r.str("challenge")
            try r.version()
            return .manifestReq(try ManifestReq(challenge: c))
        case FrameTypes.revokeNotice:
            if try r.str("reason") != "user" { throw bad(Reason.unknownEnum) }
            try r.version()
            return .revokeNotice
        default: throw bad(Reason.unknownType)
        }
    }

    private struct Rd {
        let o: JValue
        init(_ o: JValue) { self.o = o }

        func str(_ k: String) throws -> String {
            guard let v = o.member(k) else { throw bad(Reason.missingMember) }
            guard let s = v.stringValue else { throw bad(Reason.wrongType) }
            return s
        }
        func strOrNil(_ k: String) throws -> String? {
            guard let v = o.member(k) else { return nil }
            guard let s = v.stringValue else { throw bad(Reason.wrongType) }
            return s
        }
        func int(_ k: String) throws -> Int64 {
            guard let v = o.member(k) else { throw bad(Reason.missingMember) }
            guard let i = v.intValue else { throw bad(Reason.wrongType) }
            return i
        }
        func intOrNil(_ k: String) throws -> Int64? {
            guard let v = o.member(k) else { return nil }
            guard let i = v.intValue else { throw bad(Reason.wrongType) }
            return i
        }
        func bool(_ k: String) throws -> Bool {
            guard let v = o.member(k) else { throw bad(Reason.missingMember) }
            guard case let .bool(b) = v else { throw bad(Reason.wrongType) }
            return b
        }
        func obj(_ k: String) throws -> Rd {
            guard let v = o.member(k) else { throw bad(Reason.missingMember) }
            guard v.isObject else { throw bad(Reason.wrongType) }
            return Rd(v)
        }
        func enumValue<E: WireEnum>(_ k: String, _ t: E.Type) throws -> E {
            guard let e = E(rawValue: try str(k)) else { throw bad(Reason.unknownEnum) }
            return e
        }
        func array(_ k: String) throws -> [JValue] {
            guard let v = o.member(k) else { throw bad(Reason.missingMember) }
            guard let a = v.elements else { throw bad(Reason.wrongType) }
            return a
        }
        /// A set of enumerated strings; an element this node does not know is dropped (a forward-compatible peer), a non-string element is refused.
        func known<E: WireEnum>(_ k: String, _ t: E.Type) throws -> Set<E> {
            var out = Set<E>()
            for e in try array(k) {
                guard let s = e.stringValue else { throw bad(Reason.wrongType) }
                if let v = E(rawValue: s) { out.insert(v) }
            }
            return out
        }
        func endpoints(_ k: String) throws -> [Endpoint] {
            let items = try array(k)
            if items.count > Rules.maxEndpoints { throw bad(Reason.outOfRange) }
            return try items.map { e in
                guard e.isObject else { throw bad(Reason.wrongType) }
                let r = Rd(e)
                let addr = try r.str("addr"), port = try r.int("port"), via = try r.enumValue("via", Via.self)
                guard (1...65535).contains(port) else { throw bad(Reason.outOfRange) }
                return try Endpoint(addr: addr, port: Int(port), via: via)
            }
        }
        func st() throws -> St? {
            guard let v = o.member("st") else { return nil }
            guard v.isObject else { throw bad(Reason.wrongType) }
            let r = Rd(v)
            let fsm = try r.enumValue("fsm", LenderFsm.self), gov = try r.enumValue("gov", LenderGovernor.self)
            let qb = try r.int("qb"), seq = try r.int("seq"), tb = try r.int("tb")
            guard (0...2).contains(qb), (0...2).contains(tb) else { throw bad(Reason.outOfRange) }
            return try St(fsm: fsm, gov: gov, qb: Int(qb), seq: seq, tb: Int(tb))
        }
        func version() throws {
            if try int("v") != 1 { throw bad(Reason.badVersion) }
        }
    }
}
