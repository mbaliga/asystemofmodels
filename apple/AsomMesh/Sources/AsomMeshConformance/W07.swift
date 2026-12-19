// W07 (live state `asom.state/1`), the REQUESTER subset: policy/W07-live-state.json kinds stateParse, producerCheck, staleness, skew, and wire/W07-state-frames.json kinds
// wireStateDecode and wireStateProducer. NOT implemented (lender side, this lane never lends): stateBuild, wireStateBuild (the STATE builder).
// LAB, oracle: self. Written from the Kotlin lane's behaviour: agreement is cross-lane agreement, NOT independence.
import AsomMeshCore
import Foundation

public struct W07: Family {
    public init() {}
    public let name = "W07"
    public let files = ["policy/W07-live-state.json", "wire/W07-state-frames.json"]

    private let frames = W06()

    public func observe(_ v: Vector) throws -> Observed {
        switch v.kind {
        case "stateParse":
            switch StateParser.parse(Array(try v.input.str("text").utf8)) {
            case let .reject(code): return .reject(code)
            case let .ok(doc): return .ok(jo([("normal", js(String(decoding: try JCS.serialize(try StateParser.normalForm(doc)), as: UTF8.self)))]))
            }
        case "producerCheck":
            if let code = ProducerStrict.check(Array(try v.input.str("text").utf8)) { return .reject(code) }
            return .ok(jo([("conforms", .bool(true))]))
        case "staleness": return try staleness(v)
        case "skew":
            // The peer's clock is not an input of `classify`: a skewed peer cannot change the class. Every skew is asserted by construction, and the base class is observed.
            let c = Staleness.classify(try input(v))
            return .ok(jo([("class", js(c.rawValue))]))
        case "wireStateDecode": return try frames.decode(v, typed: true)
        case "wireStateProducer": return try producer(v)
        case "stateBuild", "wireStateBuild": throw NotImplemented("the STATE builder is the lender's: this lane is requester-only and never lends")
        default: throw LawViolation("unknown W07 kind \(v.kind)")
        }
    }

    private func input(_ v: Vector) throws -> StalenessInput {
        let i = v.input
        let last: Int64?
        if let l = i.member("lastSeq"), !l.isNull { last = try i.int("lastSeq") } else { last = nil }
        return StalenessInput(nowMonoMs: try i.int("nowMonoMs"), stateRxMonoMs: try i.int("rxMonoMs"), sampledAgeMs: try i.int("sampledAgeMs"), sessionClosed: try i.bool("sessionClosed"),
                              seq: try i.int("seq"), lastSeq: last, goawaySinceState: try i.bool("goaway"))
    }

    private func staleness(_ v: Vector) throws -> Observed {
        let si = try input(v)
        let cls = Staleness.classify(si)
        var m: [(String, JValue)] = [("class", js(cls.rawValue)), ("ageMs", jl(Staleness.ageMs(si))), ("probeOnly", .bool(Staleness.probeOnly(cls)))]
        if let s = v.input.member("state"), s.isObject {
            var band: BatteryBand?
            if let b = s.member("batteryBand"), let t = b.stringValue {
                guard let bb = BatteryBand(rawValue: t) else { throw LawViolation("batteryBand") }
                band = bb
            }
            let doc = StateDoc(seq: 1, sampledAgeMs: 0, fsm: .serving, powerSource: try s.str("powerSource"), charging: false, batteryBand: band, thermalBand: Int(try s.int("thermalBand")),
                               governor: .run, backend: "vulkan", commit: "4f1c2ab", confVersion: "1.0.0", held: [], queueBucket: Int(try s.int("queueBucket")), manifestSeq: nil, manifestDigest: nil)
            if let f = Staleness.fastFields(cls, doc) {
                m.append(("fast", jo([("thermalBand", ji(f.thermalBand)), ("queueBucket", ji(f.queueBucket)), ("batteryBand", f.batteryBand.map { js($0.rawValue) } ?? .null)])))
            } else {
                m.append(("fast", .null))
            }
        }
        return .ok(jo(m))
    }

    /// A STATE frame as a producer sent it, read by a TLS client: the frame layer refuses a float or a bad stream, then the producer-strict check judges the members.
    private func producer(_ v: Vector) throws -> Observed {
        let bytes = try expandBytes(try v.input.arr("bytes"))
        let d = FrameDecoder(receiver: .tlsClient)
        var events = d.feed(bytes)
        if let f = d.finish() { events.append(f) }
        for (n, ev) in events.enumerated() {
            if case let .failure(err, reason, consumed) = ev {
                return .reject(err.rawValue, detail: jo([("reason", js(reason)), ("framesBefore", ji(n)), ("consumed", jl(consumed))]))
            }
        }
        guard let first = events.first, case let .frame(f) = first else { throw LawViolation("a wireStateProducer vector without a frame") }
        if let code = ProducerStrict.check(f.payload) { return .reject(code) }
        return .ok(jo([("conforms", .bool(true))]))
    }
}
