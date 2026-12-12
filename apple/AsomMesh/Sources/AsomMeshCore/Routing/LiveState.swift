// W07, the REQUESTER half: the receiver's strict-but-tolerant parse of `asom.state/1` (LAB_SPEC 6.5, 7.2), the normal form a received document is shown in, the
// producer-strict check, and the staleness classes with the pessimistic substitution. The lender-side builder (stateBuild, wireStateBuild) is not here: this lane
// never lends. Ported from the Kotlin lane (lab/mesh-policy, LiveState.kt and Staleness.kt); agreement with it is cross-lane agreement, NOT independence.
// Presence and local-use members are never stored: a parsed `StateDoc` has no field for them (LP-1).

public enum BatteryBand: String, Sendable, Equatable, CaseIterable {
    case ge80 = "ge80", b50_79 = "50-79", b20_49 = "20-49", lt20

    /// One band lower, saturating at `lt20` (pessimistic substitution for STALE state on a battery node).
    public var lower: BatteryBand {
        switch self {
        case .ge80: return .b50_79
        case .b50_79: return .b20_49
        case .b20_49, .lt20: return .lt20
        }
    }
}

/// `asom.state/1` as a receiver holds it: integers and enums only; unknown members are never stored.
public struct StateDoc: Sendable, Equatable {
    public var seq: Int64
    public var sampledAgeMs: Int64
    public var fsm: LenderFsm
    public var powerSource: String
    public var charging: Bool
    public var batteryBand: BatteryBand?
    public var thermalBand: Int
    public var governor: LenderGovernor
    public var backend: String
    public var commit: String
    public var confVersion: String
    public var held: [String]
    public var queueBucket: Int
    public var manifestSeq: Int64?
    public var manifestDigest: String?

    public init(seq: Int64, sampledAgeMs: Int64, fsm: LenderFsm, powerSource: String, charging: Bool, batteryBand: BatteryBand?, thermalBand: Int, governor: LenderGovernor,
                backend: String, commit: String, confVersion: String, held: [String], queueBucket: Int, manifestSeq: Int64?, manifestDigest: String?) {
        self.seq = seq; self.sampledAgeMs = sampledAgeMs; self.fsm = fsm; self.powerSource = powerSource; self.charging = charging; self.batteryBand = batteryBand
        self.thermalBand = thermalBand; self.governor = governor; self.backend = backend; self.commit = commit; self.confVersion = confVersion; self.held = held
        self.queueBucket = queueBucket; self.manifestSeq = manifestSeq; self.manifestDigest = manifestDigest
    }
}

public enum StateSchema {
    public static let powerSources = ["ac", "battery", "unknown"]
    public static let backends = ["cpu", "vulkan", "metal", "opencl", "cuda", "hexagon"]
    public static let maxSampledAgeMs: Int64 = 60_000

    /// Members `asom.state/1` may have, by object path.
    static let members: [String: Set<String>] = [
        "": ["availability", "engine", "manifest", "power", "queue", "sampledAgeMs", "seq", "thermal", "v"],
        "availability": ["fsm"],
        "engine": ["backend", "commit", "confVersion", "held"],
        "manifest": ["bodyDigest", "seq"],
        "power": ["batteryBand", "charging", "source"],
        "queue": ["bucket"],
        "thermal": ["band", "governor"],
    ]

    /// Presence and local-use names, removed from the wire in r1 and r2 (LP-1).
    public static let presenceNames: Set<String> = [
        "user", "active", "inflight", "busyForMs", "loaded", "estStartS", "estStartMs", "reason", "localActive", "depth", "queuePos", "ttftMs", "totalMs", "usage",
        "screen", "idle", "foreground", "console", "login", "keyguard", "batteryPermille", "availBytes", "memory", "headroomPermille", "forecastPermille",
    ]
}

public enum StateParse: Sendable {
    case ok(StateDoc)
    case reject(String)
}

public enum StateParser {
    private struct Bad: Error { let code: String }

    private static func isHex(_ s: String) -> Bool { s.utf8.allSatisfy { ($0 >= 0x30 && $0 <= 0x39) || ($0 >= 0x61 && $0 <= 0x66) } }
    private static func isCommit(_ s: String) -> Bool { (7...40).contains(s.utf8.count) && isHex(s) }
    private static func isHex64(_ s: String) -> Bool { s.utf8.count == 64 && isHex(s) }
    private static func isSemver(_ s: String) -> Bool {
        let parts = s.split(separator: ".", omittingEmptySubsequences: false)
        return parts.count == 3 && parts.allSatisfy { !$0.isEmpty && $0.utf8.allSatisfy { $0 >= 0x30 && $0 <= 0x39 } }
    }
    private static func isDigest(_ s: String) -> Bool {
        s.utf8.count == 43 && s.utf8.allSatisfy { ($0 >= 0x30 && $0 <= 0x39) || ($0 >= 0x41 && $0 <= 0x5A) || ($0 >= 0x61 && $0 <= 0x7A) || $0 == 0x2D || $0 == 0x5F }
    }

    /// The strict-but-tolerant parse of one STATE payload. Every JSON reject code passes through; a missing or mistyped required member, an out-of-range integer or a
    /// value outside a closed enum is refused (ERR-LP-3). Unknown members are ignored and never stored. `sampledAgeMs` above 60,000 is accepted (clamped later).
    public static func parse(_ bytes: [UInt8]) -> StateParse {
        switch StrictJSON.parse(bytes) {
        case let .failure(code): return .reject(code.rawValue)
        case let .success(root):
            guard root.isObject else { return .reject("WRONG_TYPE") }
            do { return .ok(try read(root)) } catch let b as Bad { return .reject(b.code) } catch { return .reject("WRONG_TYPE") }
        }
    }

    /// The same read on an already-parsed object (a `messageEncode` vector hands members, not bytes).
    public static func parse(members root: JValue) -> StateParse {
        guard root.isObject else { return .reject("WRONG_TYPE") }
        do { return .ok(try read(root)) } catch let b as Bad { return .reject(b.code) } catch { return .reject("WRONG_TYPE") }
    }

    private static func obj(_ o: JValue, _ k: String) throws -> JValue {
        guard let v = o.member(k) else { throw Bad(code: "MISSING_MEMBER") }
        guard v.isObject else { throw Bad(code: "WRONG_TYPE") }
        return v
    }
    private static func int(_ o: JValue, _ k: String) throws -> Int64 {
        guard let v = o.member(k) else { throw Bad(code: "MISSING_MEMBER") }
        guard case let .int(i) = v else { throw Bad(code: "WRONG_TYPE") }
        return i
    }
    private static func str(_ o: JValue, _ k: String) throws -> String {
        guard let v = o.member(k) else { throw Bad(code: "MISSING_MEMBER") }
        guard case let .string(s) = v else { throw Bad(code: "WRONG_TYPE") }
        return s
    }
    private static func bool(_ o: JValue, _ k: String) throws -> Bool {
        guard let v = o.member(k) else { throw Bad(code: "MISSING_MEMBER") }
        guard case let .bool(b) = v else { throw Bad(code: "WRONG_TYPE") }
        return b
    }

    private static func read(_ root: JValue) throws -> StateDoc {
        if try int(root, "v") != 1 { throw Bad(code: "BAD_VERSION") }
        let seq = try int(root, "seq")
        if seq < 1 { throw Bad(code: "OUT_OF_RANGE") }
        let age = try int(root, "sampledAgeMs")
        if age < 0 { throw Bad(code: "OUT_OF_RANGE") }
        guard let fsm = LenderFsm(rawValue: try str(try obj(root, "availability"), "fsm")) else { throw Bad(code: "UNKNOWN_ENUM") }
        let power = try obj(root, "power")
        let source = try str(power, "source")
        if !StateSchema.powerSources.contains(source) { throw Bad(code: "UNKNOWN_ENUM") }
        let charging = try bool(power, "charging")
        var band: BatteryBand?
        guard let b = power.member("batteryBand") else { throw Bad(code: "MISSING_MEMBER") }
        switch b {
        case .null: band = nil
        case let .string(s):
            guard let bb = BatteryBand(rawValue: s) else { throw Bad(code: "UNKNOWN_ENUM") }
            band = bb
        default: throw Bad(code: "WRONG_TYPE")
        }
        let thermal = try obj(root, "thermal")
        let tb = try int(thermal, "band")
        if !(0...2).contains(tb) { throw Bad(code: "OUT_OF_RANGE") }
        guard let gov = LenderGovernor(rawValue: try str(thermal, "governor")) else { throw Bad(code: "UNKNOWN_ENUM") }
        let engine = try obj(root, "engine")
        let backend = try str(engine, "backend")
        if !StateSchema.backends.contains(backend) { throw Bad(code: "UNKNOWN_ENUM") }
        let commit = try str(engine, "commit")
        if !isCommit(commit) { throw Bad(code: "OUT_OF_RANGE") }
        let conf = try str(engine, "confVersion")
        if !isSemver(conf) { throw Bad(code: "OUT_OF_RANGE") }
        guard let heldV = engine.member("held") else { throw Bad(code: "MISSING_MEMBER") }
        guard let heldArr = heldV.elements else { throw Bad(code: "WRONG_TYPE") }
        if heldArr.count > 64 { throw Bad(code: "OUT_OF_RANGE") }
        var held: [String] = []
        for h in heldArr {
            guard let s = h.stringValue else { throw Bad(code: "WRONG_TYPE") }
            held.append(s)
        }
        if held.contains(where: { !isHex64($0) }) { throw Bad(code: "OUT_OF_RANGE") }
        let qb = try int(try obj(root, "queue"), "bucket")
        if !(0...2).contains(qb) { throw Bad(code: "OUT_OF_RANGE") }
        var mSeq: Int64?
        var mDigest: String?
        guard let m = root.member("manifest") else { throw Bad(code: "MISSING_MEMBER") }
        switch m {
        case .null: break
        case .object:
            let s = try int(m, "seq")
            if s < 1 { throw Bad(code: "OUT_OF_RANGE") }
            let d = try str(m, "bodyDigest")
            if !isDigest(d) { throw Bad(code: "OUT_OF_RANGE") }
            mSeq = s
            mDigest = d
        default: throw Bad(code: "WRONG_TYPE")
        }
        return StateDoc(seq: seq, sampledAgeMs: age, fsm: fsm, powerSource: source, charging: charging, batteryBand: band, thermalBand: Int(tb), governor: gov, backend: backend,
                        commit: commit, confVersion: conf, held: held, queueBucket: Int(qb), manifestSeq: mSeq, manifestDigest: mDigest)
    }

    /// Re-serialises a parsed document through the producer's own field list: the normal form the vectors pin. Unknown and presence members are gone, `held` is
    /// sorted (by UTF-16 code units, as hex strings are ASCII) and `sampledAgeMs` is clamped. Throws on a document a producer could not have built.
    public static func normalForm(_ d: StateDoc) throws -> JValue {
        guard d.seq >= 1 else { throw bad(Reason.outOfRange) }
        func o(_ p: [(String, JValue)]) -> JValue { .object(p.map { JMember(name: $0.0, value: $0.1) }) }
        let manifest: JValue
        if let s = d.manifestSeq, let g = d.manifestDigest { manifest = o([("bodyDigest", .string(g)), ("seq", .int(s))]) } else { manifest = .null }
        return o([
            ("availability", o([("fsm", .string(d.fsm.rawValue))])),
            ("engine", o([("backend", .string(d.backend)), ("commit", .string(d.commit)), ("confVersion", .string(d.confVersion)), ("held", .array(d.held.sorted().map { .string($0) }))])),
            ("manifest", manifest),
            ("power", o([("batteryBand", d.batteryBand.map { .string($0.rawValue) } ?? .null), ("charging", .bool(d.charging)), ("source", .string(d.powerSource))])),
            ("queue", o([("bucket", .int(Int64(d.queueBucket)))])),
            ("sampledAgeMs", .int(min(max(d.sampledAgeMs, 0), StateSchema.maxSampledAgeMs))),
            ("seq", .int(d.seq)),
            ("thermal", o([("band", .int(Int64(d.thermalBand))), ("governor", .string(d.governor.rawValue))])),
            ("v", .int(1)),
        ])
    }
}

/// W07's producer-strict check: what a producer of `asom.state/1` may emit. A receiver ignores unknown members; a producer must not send them.
public enum ProducerStrict {
    /// Nil when the document conforms; `PRESENCE_FIELD` for a presence or local-use member, `UNKNOWN_MEMBER` for any other addition, or the parse code.
    public static func check(_ bytes: [UInt8]) -> String? {
        let root: JValue
        switch StrictJSON.parse(bytes) {
        case let .failure(code): return code.rawValue
        case let .success(v):
            guard v.isObject else { return "WRONG_TYPE" }
            root = v
        }
        var unknown = false

        func names(_ v: JValue) -> Set<String> {
            switch v {
            case let .object(m): return Set(m.map(\.name)).union(m.flatMap { names($0.value) })
            case let .array(a): return Set(a.flatMap { names($0) })
            default: return []
            }
        }
        // A container where the schema has a scalar is itself unknown, and a presence name anywhere inside it is still a presence field.
        func scan(_ v: JValue) -> String? {
            if !names(v).isDisjoint(with: StateSchema.presenceNames) { return "PRESENCE_FIELD" }
            if v.isObject || v.elements != nil { unknown = true }
            return nil
        }
        func walk(_ o: JValue, _ path: String) -> String? {
            guard let allowed = StateSchema.members[path], let ms = o.members else { return nil }
            for m in ms {
                if !allowed.contains(m.name) {
                    if StateSchema.presenceNames.contains(m.name) { return "PRESENCE_FIELD" }
                    unknown = true
                    if let c = scan(m.value) { return c }
                } else if StateSchema.members[m.name] != nil {
                    if m.value.isObject { if let c = walk(m.value, m.name) { return c } } else if m.value.elements != nil { if let c = scan(m.value) { return c } }
                } else if path == "engine" && m.name == "held", let items = m.value.elements {
                    for i in items { if let c = scan(i) { return c } }
                } else if m.value.isObject || m.value.elements != nil {
                    if let c = scan(m.value) { return c }
                }
            }
            return nil
        }
        if let c = walk(root, "") { return c }
        return unknown ? "UNKNOWN_MEMBER" : nil
    }
}

public enum Freshness: String, Sendable { case fresh = "FRESH", warm = "WARM", stale = "STALE", expired = "EXPIRED" }

/// Everything staleness reads, all on the REQUESTER's monotonic clock. The peer's wall clock has no field here, so a wrong peer clock cannot change a class.
public struct StalenessInput: Sendable {
    public var nowMonoMs: Int64, stateRxMonoMs: Int64, sampledAgeMs: Int64
    public var sessionClosed: Bool
    public var seq: Int64
    public var lastSeq: Int64?
    public var goawaySinceState: Bool
    public init(nowMonoMs: Int64, stateRxMonoMs: Int64, sampledAgeMs: Int64, sessionClosed: Bool, seq: Int64, lastSeq: Int64?, goawaySinceState: Bool) {
        self.nowMonoMs = nowMonoMs; self.stateRxMonoMs = stateRxMonoMs; self.sampledAgeMs = sampledAgeMs; self.sessionClosed = sessionClosed
        self.seq = seq; self.lastSeq = lastSeq; self.goawaySinceState = goawaySinceState
    }
}

public enum Staleness {
    public static let freshMax: Int64 = 5_000, warmMax: Int64 = 30_000, staleMax: Int64 = 300_000, sampledAgeCap: Int64 = 60_000, closedSessionMax: Int64 = 30_000

    /// `ageMs = (nowMono - rxMono) + min(sampledAgeMs, 60,000)`.
    public static func ageMs(_ i: StalenessInput) -> Int64 { (i.nowMonoMs &- i.stateRxMonoMs) &+ min(i.sampledAgeMs, sampledAgeCap) }

    /// FRESH <= 5,000 < WARM <= 30,000 < STALE <= 300,000 < EXPIRED; also EXPIRED if the session is closed and the state is older than 30,000, if `seq` went strictly
    /// backwards (an equal `seq` is a repeat, ERR-LP-4), or if a GOAWAY arrived since. The peer's wall clock is deliberately not a parameter.
    public static func classify(_ i: StalenessInput) -> Freshness {
        let age = ageMs(i)
        if i.goawaySinceState { return .expired }
        if let l = i.lastSeq, i.seq < l { return .expired }
        if i.sessionClosed && age > closedSessionMax { return .expired }
        if age <= freshMax { return .fresh }
        if age <= warmMax { return .warm }
        if age <= staleMax { return .stale }
        return .expired
    }

    /// Fail closed: only a known `ac` source is not on battery.
    public static func onBattery(_ source: String) -> Bool { source != "ac" }

    public struct Fast: Sendable, Equatable {
        public let thermalBand: Int, queueBucket: Int
        public let batteryBand: BatteryBand?
    }

    /// The fast fields a router may read, after the STALE pessimistic substitution (R4-L-17): `min(2, last + 1)` when `last >= 1` for thermal and queue, battery one
    /// band lower on a battery node. FRESH and WARM pass the received values; EXPIRED yields nothing.
    public static func fastFields(_ f: Freshness, _ d: StateDoc) -> Fast? {
        switch f {
        case .fresh, .warm: return Fast(thermalBand: d.thermalBand, queueBucket: d.queueBucket, batteryBand: d.batteryBand)
        case .expired: return nil
        case .stale:
            return Fast(thermalBand: d.thermalBand >= 1 ? min(2, d.thermalBand + 1) : d.thermalBand, queueBucket: d.queueBucket >= 1 ? min(2, d.queueBucket + 1) : d.queueBucket,
                        batteryBand: onBattery(d.powerSource) ? d.batteryBand?.lower : d.batteryBand)
        }
    }

    public static func probeOnly(_ f: Freshness) -> Bool { f == .expired }
}
