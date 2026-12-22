// The five pairing messages (LAB_SPEC 7.2, 7.3). All travel on stream 1 of a pairing-mode connection.

public enum PairEnums {
    public static let platforms = ["android", "ios", "ipados", "macos", "linux", "windows", "ubuntu-touch"]
    public static let keyTiers = ["strongbox", "tee", "secure-enclave", "tpm", "os-keystore", "file"]
    public static let vias = ["lan", "overlay"]
    public static let maxNameCodePoints = 32
}

public struct PairEndpoint: Sendable, Equatable {
    public let addr: String
    public let port: Int
    public let via: String
    public init(addr: String, port: Int, via: String) {
        self.addr = addr
        self.port = port
        self.via = via
    }
}

public struct PairHello: Sendable, Equatable {
    public let nonceS: [UInt8], proof: [UInt8]
    public let name: String, platform: String, keyTier: String
    public let endpoints: [PairEndpoint]
    public init(nonceS: [UInt8], proof: [UInt8], name: String, platform: String, keyTier: String, endpoints: [PairEndpoint]) {
        self.nonceS = nonceS; self.proof = proof; self.name = name; self.platform = platform; self.keyTier = keyTier; self.endpoints = endpoints
    }
}

public struct PairChallenge: Sendable, Equatable {
    public let nonceD: [UInt8]
    public let name: String, platform: String, keyTier: String
}

/// `reveal` is S's `nonce_S`, sent with S's approval under the R3 profile; D checks it against the commitment in `PAIR_HELLO`.
public struct PairDecision: Sendable, Equatable {
    public let approve: Bool
    public let reveal: [UInt8]?
    public init(approve: Bool, reveal: [UInt8]? = nil) {
        self.approve = approve
        self.reveal = reveal
    }
}

/// `PAIR_COMMIT` carries only the transcript: `locSeed` is withdrawn in r3 (D12.6), and a received one is ignored like any unknown member.
public struct PairCommit: Sendable, Equatable { public let transcript: [UInt8] }
public struct PairCommitAck: Sendable, Equatable {
    public let transcript: [UInt8]
    public init(transcript: [UInt8]) { self.transcript = transcript }
}

public enum MsgParse<T: Sendable>: Sendable {
    case ok(T)
    case reject(code: String, why: String)
}

private func jobj(_ m: [(String, JValue)]) -> JValue { .object(m.map { JMember(name: $0.0, value: $0.1) }) }

public enum PairMessages {
    private static func b64(_ b: [UInt8]) -> String { Base64Strict.encodeURL(b) }
    private static func cps(_ s: String) -> Int { s.unicodeScalars.count }
    private static func ser(_ v: JValue) -> [UInt8] { (try? JCS.serialize(v)) ?? [] }

    private static func nameOk(_ s: String) -> Bool {
        (1...PairEnums.maxNameCodePoints).contains(cps(s)) && QrUri.decodeName(QrUri.percentEncode(s)) != nil
    }

    public static func encodeHello(_ m: PairHello) -> [UInt8] {
        precondition(m.nonceS.count == 32 && m.proof.count == 32 && PairEnums.platforms.contains(m.platform) && PairEnums.keyTiers.contains(m.keyTier) && m.endpoints.count <= 4)
        precondition(nameOk(m.name))
        return ser(jobj([("v", .int(1)), ("nonceS", .string(b64(m.nonceS))), ("proof", .string(b64(m.proof))), ("name", .string(m.name)), ("platform", .string(m.platform)),
                         ("keyTier", .string(m.keyTier)),
                         ("endpoints", .array(m.endpoints.map { jobj([("addr", .string($0.addr)), ("port", .int(Int64($0.port))), ("via", .string($0.via))]) }))]))
    }

    public static func encodeChallenge(_ m: PairChallenge) -> [UInt8] {
        precondition(m.nonceD.count == 32 && PairEnums.platforms.contains(m.platform) && PairEnums.keyTiers.contains(m.keyTier) && nameOk(m.name))
        return ser(jobj([("v", .int(1)), ("nonceD", .string(b64(m.nonceD))), ("name", .string(m.name)), ("platform", .string(m.platform)), ("keyTier", .string(m.keyTier))]))
    }

    public static func encodeDecision(_ m: PairDecision) -> [UInt8] {
        guard let r = m.reveal else { return ser(jobj([("v", .int(1)), ("approve", .bool(m.approve))])) }
        precondition(r.count == 32)
        return ser(jobj([("v", .int(1)), ("approve", .bool(m.approve)), ("reveal", .string(b64(r)))]))
    }

    public static func encodeCommit(_ m: PairCommit) -> [UInt8] {
        precondition(m.transcript.count == 32)
        return ser(jobj([("v", .int(1)), ("transcript", .string(b64(m.transcript)))]))
    }

    public static func encodeCommitAck(_ m: PairCommitAck) -> [UInt8] {
        precondition(m.transcript.count == 32)
        return ser(jobj([("v", .int(1)), ("transcript", .string(b64(m.transcript)))]))
    }

    private static func root(_ payload: [UInt8]) -> (JValue?, (String, String)?) {
        guard case let .success(v) = StrictJSON.parse(payload) else { return (nil, ("PROTOCOL_ERROR", "the payload is not strict JSON")) }
        guard v.isObject else { return (nil, ("PROTOCOL_ERROR", "the payload is not a JSON object")) }
        guard let ver = v.member("v"), case let .int(n) = ver else { return (nil, ("PROTOCOL_ERROR", "v is missing or not an integer")) }
        if n != 1 { return (nil, ("VERSION_UNSUPPORTED", "only v 1 exists")) }
        return (v, nil)
    }

    private static func str(_ o: JValue, _ k: String) -> String? { o.member(k)?.stringValue }

    private static func fixed32(_ o: JValue, _ k: String) -> [UInt8]? {
        guard let s = str(o, k), s.utf8.count == 43, let b = Base64Strict.decodeURLNoPad(s), b.count == 32 else { return nil }
        return b
    }

    private static func name(_ o: JValue) -> String? {
        guard let n = str(o, "name"), nameOk(n) else { return nil }
        return n
    }

    private static func bad<T>(_ what: String) -> MsgParse<T> { .reject(code: "PROTOCOL_ERROR", why: "\(what) is missing or invalid") }

    public static func parseHello(_ payload: [UInt8]) -> MsgParse<PairHello> {
        let (o, rej) = root(payload)
        guard let o else { return .reject(code: rej!.0, why: rej!.1) }
        guard let nonceS = fixed32(o, "nonceS") else { return bad("nonceS") }
        guard let proof = fixed32(o, "proof") else { return bad("proof") }
        guard let name = name(o) else { return bad("name") }
        guard let platform = str(o, "platform"), PairEnums.platforms.contains(platform) else { return bad("platform") }
        guard let tier = str(o, "keyTier"), PairEnums.keyTiers.contains(tier) else { return bad("keyTier") }
        guard let eps = o.member("endpoints")?.elements, eps.count <= 4 else { return bad("endpoints") }
        var list: [PairEndpoint] = []
        for e in eps {
            guard e.isObject else { return bad("an endpoint") }
            guard let addr = str(e, "addr"), Endpoints.ipv4Octets(addr) != nil || Endpoints.ipv6Groups(addr) != nil else { return bad("an endpoint addr") }
            guard let port = e.member("port")?.intValue, (1...65535).contains(port) else { return bad("an endpoint port") }
            guard let via = str(e, "via"), PairEnums.vias.contains(via) else { return bad("an endpoint via") }
            list.append(PairEndpoint(addr: addr, port: Int(port), via: via))
        }
        return .ok(PairHello(nonceS: nonceS, proof: proof, name: name, platform: platform, keyTier: tier, endpoints: list))
    }

    public static func parseChallenge(_ payload: [UInt8]) -> MsgParse<PairChallenge> {
        let (o, rej) = root(payload)
        guard let o else { return .reject(code: rej!.0, why: rej!.1) }
        guard let nonceD = fixed32(o, "nonceD") else { return bad("nonceD") }
        guard let name = name(o) else { return bad("name") }
        guard let platform = str(o, "platform"), PairEnums.platforms.contains(platform) else { return bad("platform") }
        guard let tier = str(o, "keyTier"), PairEnums.keyTiers.contains(tier) else { return bad("keyTier") }
        return .ok(PairChallenge(nonceD: nonceD, name: name, platform: platform, keyTier: tier))
    }

    public static func parseDecision(_ payload: [UInt8]) -> MsgParse<PairDecision> {
        let (o, rej) = root(payload)
        guard let o else { return .reject(code: rej!.0, why: rej!.1) }
        guard let a = o.member("approve"), case let .bool(approve) = a else { return bad("approve") }
        if o.member("reveal") == nil { return .ok(PairDecision(approve: approve)) }
        guard let r = fixed32(o, "reveal") else { return bad("reveal") }
        return .ok(PairDecision(approve: approve, reveal: r))
    }

    public static func parseCommit(_ payload: [UInt8]) -> MsgParse<PairCommit> {
        let (o, rej) = root(payload)
        guard let o else { return .reject(code: rej!.0, why: rej!.1) }
        guard let t = fixed32(o, "transcript") else { return bad("transcript") }
        return .ok(PairCommit(transcript: t))
    }

    public static func parseCommitAck(_ payload: [UInt8]) -> MsgParse<PairCommitAck> {
        let (o, rej) = root(payload)
        guard let o else { return .reject(code: rej!.0, why: rej!.1) }
        guard let t = fixed32(o, "transcript") else { return bad("transcript") }
        return .ok(PairCommitAck(transcript: t))
    }
}
