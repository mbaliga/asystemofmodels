// W04 `registry` vectors: the peer registry state machine of trust.md 4.7, driven through an in-memory store with fault injection.
import AsomMeshCore
import Foundation

enum Registry {
    private static func statusName(_ l: StatusLookup) -> String {
        switch l {
        case .absent: return "ABSENT"
        case let .known(s): return s.rawValue
        case .corrupt: return "CORRUPT"
        case .unreadable: return "UNREADABLE"
        }
    }

    private static func resultText(_ r: RegistryResult) -> String {
        switch r {
        case let .changed(c): return "Changed(\(c.from?.rawValue ?? "none")>\(c.to?.rawValue ?? "none"),\(c.goaway?.rawValue ?? "none"))"
        case .updated: return "Updated"
        case let .refused(code): return "Refused(\(code.rawValue))"
        }
    }

    private static func scopes(_ o: JValue, _ k: String) throws -> Set<Scope> {
        var out = Set<Scope>()
        for s in try o.strings(k) {
            guard let sc = Scope(rawValue: s) else { throw LawViolation("unknown scope \(s)") }
            out.insert(sc)
        }
        return out
    }

    private static func outboundKind(_ d: OutboundDecision) -> String { if case .allow = d { return "allow" } else { return "deny" } }

    static func evaluate(_ i: JValue) throws -> Observed {
        let store = InMemoryPeerStore()
        let reg = PeerRegistry(store)
        var trace: [String] = []
        func st(_ p: Pin) -> String { statusName(reg.statusLookup(p)) }
        for o in try i.arr("ops") {
            let op = try o.str("op")
            let pin = try o.strOrNil("pin").map { s -> Pin in
                guard let p = Pin.fromNodeId(s) else { throw LawViolation("pin") }
                return p
            }
            func need() throws -> Pin {
                guard let p = pin else { throw LawViolation("op \(op) needs a pin") }
                return p
            }
            let before = pin.map(st)
            switch op {
            case "commit":
                let p = try need()
                let clazz: PeerClass = try o.str("clazz") == "own" ? .own : .other
                let c = PairingCeremony(pin: p, label: "peer", platform: "linux", clazz: clazz, transcript: [UInt8](repeating: 7, count: 32), grantedInbound: try scopes(o, "scopes"))
                if try o.bool("remote") { c.remoteApprove() }
                if try o.bool("local") { c.localApprove() }
                let r = reg.commitPairing(c, nowMs: try o.int("nowMs"))
                trace.append("commit:" + resultText(r))
                if st(p) == "PAIRED" && before != "PAIRED" {
                    let l = try o.bool("local"), rm = try o.bool("remote")
                    if !(l && rm) { throw LawViolation("L1: a row reached PAIRED without both approvals") }
                }
            case "pause": trace.append("pause:" + resultText(reg.pause(try need(), nowMs: try o.int("nowMs"))))
            case "restore":
                let p = try need()
                let r = reg.restore(p, nowMs: try o.int("nowMs"))
                trace.append("restore:" + resultText(r))
                if case .changed = r, before != "SUSPENDED" { throw LawViolation("L4: a row reached PAIRED by Restore from \(before ?? "?")") }
            case "revoke": trace.append("revoke:" + resultText(reg.revoke(try need(), nowMs: try o.int("nowMs"))))
            case "forget":
                let p = try need()
                let r = reg.forget(p)
                trace.append("forget:" + resultText(r))
                if case .changed = r, before != "REVOKED" { throw LawViolation("L3: Forget removed a row that was not REVOKED") }
            case "setScopes":
                let p = try need()
                let sBefore = reg.authorizeOutbound(p)
                trace.append("setScopes:" + resultText(reg.setInboundScopes(p, try scopes(o, "scopes"))))
                if outboundKind(sBefore) != outboundKind(reg.authorizeOutbound(p)) { throw LawViolation("changing inbound scopes changed the outbound direction") }
            case "setRoute":
                let p = try need()
                let g = reg.granted(p)
                guard let ceiling = RouteCeiling(rawValue: try o.str("ceiling")) else { throw LawViolation("ceiling") }
                trace.append("setRoute:" + resultText(reg.setRoute(p, enabled: try o.bool("enabled"), ceiling: ceiling)))
                if reg.granted(p) != g { throw LawViolation("changing the outbound route changed the inbound scopes") }
            case "net":
                let p = try need()
                let e: NetworkEvent
                switch try o.str("event") {
                case "hint":
                    guard let f = Pin.fromNodeId(try o.str("frm")) else { throw LawViolation("frm") }
                    e = .revocationHint(from: f, target: p)
                case "statusClaim":
                    guard let c = PeerStatus(rawValue: try o.str("status")) else { throw LawViolation("status") }
                    e = .statusClaim(pin: p, claimed: c)
                case "revokeNotice": e = .revokeNotice(from: p)
                case "pairMessage": e = .pairMessage(pin: p)
                default: throw LawViolation("unknown network event")
                }
                trace.append("net:" + resultText(reg.onNetworkEvent(e)))
                if st(p) != before { throw LawViolation("L1/L3: a network event changed a registry row") }
            case "status": trace.append("status:" + st(try need()))
            case "authorize":
                let p = try need()
                let d = reg.authorize(p, scope: try o.str("scope"))
                switch d {
                case .allow: trace.append("authorize:Allow")
                case let .deny(r): trace.append("authorize:Deny(\(r.rawValue))")
                }
                if d == .allow && st(p) != "PAIRED" { throw LawViolation("L2: authorize allowed a peer that is not PAIRED") }
            case "authorizeOut":
                let p = try need()
                let d = reg.authorizeOutbound(p)
                switch d {
                case let .allow(c): trace.append("authorizeOut:Allow(\(c.rawValue))")
                case let .deny(r): trace.append("authorizeOut:Deny(\(r.rawValue))")
                }
                if case .allow = d, st(p) != "PAIRED" { throw LawViolation("outbound routing allowed to a peer that is not PAIRED") }
            case "granted":
                let p = try need()
                trace.append("granted:" + reg.granted(p).map(\.rawValue).joined(separator: ","))
                if st(p) != "PAIRED" && !reg.granted(p).isEmpty { throw LawViolation("a peer that is not PAIRED was granted scopes") }
            case "session":
                let p = try need()
                let d = reg.sessionDecision(p)
                switch d {
                case .keep: trace.append("session:Keep")
                case let .goaway(r): trace.append("session:Goaway(\(r.rawValue))")
                }
                if d == .keep && st(p) != "PAIRED" { throw LawViolation("a session of a peer that is not PAIRED is kept") }
            case "plant":
                store.plant(StoredRow(pin: try need(), label: "peer", platform: "linux", clazz: "own", status: Int(try o.int("status")), inboundScopesJson: try o.str("scopesJson"),
                                      routeEnabled: 0, routeCeiling: "D1", pairTranscript: nil, confirmedByPeer: false, statusReason: "user", statusChangedAt: 0))
                trace.append("plant:ok")
            case "fault":
                store.failReads = try o.bool("reads")
                store.failWrites = try o.bool("writes")
                trace.append("fault:ok")
            default: throw LawViolation("unknown registry op \(op)")
            }
        }
        return .ok(jo([("trace", jstrings(trace))]))
    }
}
