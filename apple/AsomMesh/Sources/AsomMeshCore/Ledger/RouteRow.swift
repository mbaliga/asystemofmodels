// The mesh ledger row (LAB_SPEC 7.5, A9): the 13 v1 columns, the 20 mesh columns of design 8.4 and `sessionId`. Every column is present in the JSONL,
// null when unset. One JCS line per row, so a row has exactly one byte form.
//
// This lane's rows are peer rows: they carry no cost (`costEst` is nil and `costBasis` "none"), so the one v1 double never has to be rendered here.
// The request-level terminal row (reach, servedClass, X-Asom-* echo) belongs to the router of s3-apple-app, which fills the same record.

public enum LedgerEgress: String, Sendable {
    case local, cloud, catalogue, download, peer, contribution

    /// Position in the reach order local < peer < cloud. Nil for classes that never carry request content.
    public var reachRank: Int? {
        switch self {
        case .local: return 0
        case .peer: return 1
        case .cloud: return 2
        default: return nil
        }
    }
}

public enum LedgerPhase: String, Sendable { case intent, outcome }

public enum MeshKind: String, Sendable {
    case inferSent = "infer-sent", inferServed = "infer-served", dial, session, control, inboundRefused = "inbound-refused"
    case manifestSent = "manifest-sent", manifestReceived = "manifest-received", pairing, revocation
}

public enum OverheadBasis: String, Sendable { case measured, estimated }
public enum PeerPath: String, Sendable { case lan, overlay }

public struct RouteRow: Sendable, Equatable {
    public var ts: Int64
    public var callerPkg: String
    public var requestedModel: String
    public var servedProvider: String?
    public var servedModel: String?
    public var egress: LedgerEgress
    public var bytesOut: Int64
    public var tokensIn: Int64?
    public var tokensOut: Int64?
    public var costBasis: String
    public var latencyMs: Int64
    public var status: Int
    public var requestId: String?
    public var attemptId: String?
    public var phase: LedgerPhase?
    public var attemptIndex: Int?
    public var reach: LedgerEgress?
    public var terminal: Bool?
    public var servedClass: LedgerEgress?
    public var peerNode: String?
    public var peerAlias: String?
    public var peerPath: PeerPath?
    public var meshKind: MeshKind?
    public var bytesIn: Int64?
    public var meshCode: String?
    public var destAddr: String?
    public var addrSource: String?
    public var routeReason: String?
    public var routeDetail: String?
    public var droppedFields: [String]?
    public var overheadBytes: Int64?
    public var overheadBasis: OverheadBasis?
    public var sessionId: String?

    public init(ts: Int64, callerPkg: String, requestedModel: String, servedProvider: String? = nil, servedModel: String? = nil, egress: LedgerEgress,
                bytesOut: Int64 = 0, tokensIn: Int64? = nil, tokensOut: Int64? = nil, costBasis: String = "none", latencyMs: Int64 = 0, status: Int = 0,
                requestId: String? = nil, attemptId: String? = nil, phase: LedgerPhase? = nil, attemptIndex: Int? = nil, reach: LedgerEgress? = nil,
                terminal: Bool? = nil, servedClass: LedgerEgress? = nil, peerNode: String? = nil, peerAlias: String? = nil, peerPath: PeerPath? = nil,
                meshKind: MeshKind? = nil, bytesIn: Int64? = nil, meshCode: String? = nil, destAddr: String? = nil, addrSource: String? = nil,
                routeReason: String? = nil, routeDetail: String? = nil, droppedFields: [String]? = nil, overheadBytes: Int64? = nil,
                overheadBasis: OverheadBasis? = nil, sessionId: String? = nil) {
        self.ts = ts; self.callerPkg = callerPkg; self.requestedModel = requestedModel; self.servedProvider = servedProvider; self.servedModel = servedModel
        self.egress = egress; self.bytesOut = bytesOut; self.tokensIn = tokensIn; self.tokensOut = tokensOut; self.costBasis = costBasis; self.latencyMs = latencyMs
        self.status = status; self.requestId = requestId; self.attemptId = attemptId; self.phase = phase; self.attemptIndex = attemptIndex; self.reach = reach
        self.terminal = terminal; self.servedClass = servedClass; self.peerNode = peerNode; self.peerAlias = peerAlias; self.peerPath = peerPath
        self.meshKind = meshKind; self.bytesIn = bytesIn; self.meshCode = meshCode; self.destAddr = destAddr; self.addrSource = addrSource
        self.routeReason = routeReason; self.routeDetail = routeDetail; self.droppedFields = droppedFields; self.overheadBytes = overheadBytes
        self.overheadBasis = overheadBasis; self.sessionId = sessionId
    }

    public static let dialCodes: Set<String> = ["connected", "refused", "timeout", "pin-mismatch", "not-tls", "local-network-denied", "firewall-blocked"]

    /// Every rule a row must satisfy before any sink accepts it. Empty when the row is well formed.
    public func violations() -> [String] {
        var out: [String] = []
        func need(_ ok: Bool, _ what: String) { if !ok { out.append(what) } }
        need(bytesOut >= 0, "bytesOut is negative")
        need((bytesIn ?? 0) >= 0, "bytesIn is negative")
        need((overheadBytes ?? 0) >= 0, "overheadBytes is negative")
        need(["usage", "heuristic", "none"].contains(costBasis), "costBasis is not usage, heuristic or none")
        need(costBasis == "none", "this lane writes no cost")
        if phase == .intent {
            need(bytesOut == 0 && bytesIn == nil, "an intent row carries no bytes")
            need(tokensIn == nil && tokensOut == nil, "an intent row carries no tokens or cost")
            need(overheadBytes == nil, "an intent row carries no overhead")
            need(status == 0, "an intent row has status 0")
        }
        need((overheadBytes == nil) == (overheadBasis == nil), "overheadBytes and overheadBasis go together")
        if destAddr != nil || addrSource != nil { need(meshKind == .dial, "an address appears only in DIAL rows (P5)") }
        if meshKind == .dial {
            need(destAddr != nil && ["qr", "hello", "user", "lastKnown"].contains(addrSource ?? ""), "a DIAL row carries destAddr and addrSource in qr|hello|user|lastKnown")
            if phase == .outcome { need(RouteRow.dialCodes.contains(meshCode ?? ""), "a DIAL outcome code is a closed code") }
        }
        if overheadBytes != nil { need(meshKind == .dial || meshKind == .session, "overhead is recorded on DIAL and SESSION rows only") }
        if let k = meshKind {
            need(egress == .peer, "every mesh row has egress peer (the destination class)")
            if k != .inboundRefused { need(sessionId != nil, "a mesh row names its session") }
            if k == .inferSent || k == .inferServed { need(phase != nil && attemptId != nil, "an attempt row has a phase and an attemptId") }
            if k == .control { need(ClosedCodes.isControlCode(meshCode), "a CONTROL row's meshCode is a frame name, ERROR:<MeshError> or GOAWAY:<reason>") }
            if k == .inferServed { need(requestId == nil, "a lender row never carries a requestId") }
            if k != .inferSent && k != .inferServed && k != .dial { need(phase == nil, "\(k.rawValue) rows are single rows without a phase") }
        } else {
            need(sessionId == nil, "only mesh rows carry a session id")
        }
        if terminal == true {
            need(reach?.reachRank != nil, "a terminal row carries a reach in local|peer|cloud")
            need(meshKind == nil && phase == nil, "the terminal row is a request row, not an attempt row")
        }
        need(servedClass == nil || servedClass?.reachRank != nil, "servedClass is one of local|peer|cloud")
        return out
    }

    public static let columns: [String] = [
        "ts", "callerPkg", "requestedModel", "servedProvider", "servedModel", "egress", "bytesOut", "tokensIn", "tokensOut", "costEst", "costBasis", "latencyMs", "status",
        "requestId", "attemptId", "phase", "attemptIndex", "reach", "terminal", "servedClass", "peerNode", "peerAlias", "peerPath", "meshKind", "bytesIn", "meshCode",
        "destAddr", "addrSource", "routeReason", "routeDetail", "droppedFields", "overheadBytes", "overheadBasis", "sessionId",
    ]

    /// The JSONL row object. Integers stay integers; every column is present, null when unset (`costEst` is always null on this lane's rows).
    public func toRow() -> JValue {
        func s(_ v: String?) -> JValue { v.map { .string($0) } ?? .null }
        func n(_ v: Int64?) -> JValue { v.map { .int($0) } ?? .null }
        let m: [(String, JValue)] = [
            ("ts", .int(ts)), ("callerPkg", .string(callerPkg)), ("requestedModel", .string(requestedModel)), ("servedProvider", s(servedProvider)),
            ("servedModel", s(servedModel)), ("egress", .string(egress.rawValue)), ("bytesOut", .int(bytesOut)), ("tokensIn", n(tokensIn)), ("tokensOut", n(tokensOut)),
            ("costEst", .null), ("costBasis", .string(costBasis)), ("latencyMs", .int(latencyMs)), ("status", .int(Int64(status))), ("requestId", s(requestId)),
            ("attemptId", s(attemptId)), ("phase", s(phase?.rawValue)), ("attemptIndex", n(attemptIndex.map(Int64.init))), ("reach", s(reach?.rawValue)),
            ("terminal", terminal.map { .bool($0) } ?? .null), ("servedClass", s(servedClass?.rawValue)), ("peerNode", s(peerNode)), ("peerAlias", s(peerAlias)),
            ("peerPath", s(peerPath?.rawValue)), ("meshKind", s(meshKind?.rawValue)), ("bytesIn", n(bytesIn)), ("meshCode", s(meshCode)), ("destAddr", s(destAddr)),
            ("addrSource", s(addrSource)), ("routeReason", s(routeReason)), ("routeDetail", s(routeDetail)),
            ("droppedFields", droppedFields.map { .array($0.map { .string($0) }) } ?? .null), ("overheadBytes", n(overheadBytes)),
            ("overheadBasis", s(overheadBasis?.rawValue)), ("sessionId", s(sessionId)),
        ]
        return .object(m.map { JMember(name: $0.0, value: $0.1) })
    }

    /// One JSONL line without its newline: JCS bytes.
    public func toRowBytes() -> [UInt8] { (try? JCS.serialize(toRow())) ?? [] }

    /// Strict decoder for a row this module wrote: every column present, no other member, every enum a known wire value.
    public static func fromRow(_ o: JValue) -> RouteRow? {
        guard let members = o.members, Set(members.map(\.name)) == Set(columns), members.count == columns.count else { return nil }
        func str(_ k: String) -> String?? {
            guard let v = o.member(k) else { return .none }
            if v.isNull { return .some(nil) }
            if let s = v.stringValue { return .some(s) }
            return .none
        }
        func int(_ k: String) -> Int64?? {
            guard let v = o.member(k) else { return .none }
            if v.isNull { return .some(nil) }
            if let i = v.intValue { return .some(i) }
            return .none
        }
        guard case let .some(callerPkg?) = str("callerPkg"), case let .some(requestedModel?) = str("requestedModel"), case let .some(egressText?) = str("egress"),
              let egress = LedgerEgress(rawValue: egressText), case let .some(ts?) = int("ts"), case let .some(bytesOut?) = int("bytesOut"),
              case let .some(latency?) = int("latencyMs"), case let .some(status?) = int("status"), case let .some(costBasis?) = str("costBasis") else { return nil }
        func enumOf<E: RawRepresentable>(_ k: String, _: E.Type) -> E?? where E.RawValue == String {
            guard case let .some(s) = str(k) else { return .none }
            guard let s else { return .some(nil) }
            guard let e = E(rawValue: s) else { return .none }
            return .some(e)
        }
        guard case let .some(phase) = enumOf("phase", LedgerPhase.self), case let .some(reach) = enumOf("reach", LedgerEgress.self),
              case let .some(servedClass) = enumOf("servedClass", LedgerEgress.self), case let .some(peerPath) = enumOf("peerPath", PeerPath.self),
              case let .some(meshKind) = enumOf("meshKind", MeshKind.self), case let .some(basis) = enumOf("overheadBasis", OverheadBasis.self),
              case let .some(servedProvider) = str("servedProvider"), case let .some(servedModel) = str("servedModel"), case let .some(requestId) = str("requestId"),
              case let .some(attemptId) = str("attemptId"), case let .some(peerNode) = str("peerNode"), case let .some(peerAlias) = str("peerAlias"),
              case let .some(meshCode) = str("meshCode"), case let .some(destAddr) = str("destAddr"), case let .some(addrSource) = str("addrSource"),
              case let .some(routeReason) = str("routeReason"), case let .some(routeDetail) = str("routeDetail"), case let .some(sessionId) = str("sessionId"),
              case let .some(tokensIn) = int("tokensIn"), case let .some(tokensOut) = int("tokensOut"), case let .some(bytesIn) = int("bytesIn"),
              case let .some(overhead) = int("overheadBytes"), case let .some(attemptIndex) = int("attemptIndex") else { return nil }
        var terminal: Bool?
        if let t = o.member("terminal") {
            if case let .bool(b) = t { terminal = b } else if !t.isNull { return nil }
        }
        var dropped: [String]?
        if let d = o.member("droppedFields"), !d.isNull {
            guard let a = d.elements else { return nil }
            dropped = a.compactMap(\.stringValue)
            if dropped!.count != a.count { return nil }
        }
        return RouteRow(ts: ts, callerPkg: callerPkg, requestedModel: requestedModel, servedProvider: servedProvider, servedModel: servedModel, egress: egress, bytesOut: bytesOut,
                        tokensIn: tokensIn, tokensOut: tokensOut, costBasis: costBasis, latencyMs: latency, status: Int(status), requestId: requestId, attemptId: attemptId,
                        phase: phase, attemptIndex: attemptIndex.map { Int($0) }, reach: reach, terminal: terminal, servedClass: servedClass, peerNode: peerNode,
                        peerAlias: peerAlias, peerPath: peerPath, meshKind: meshKind, bytesIn: bytesIn, meshCode: meshCode, destAddr: destAddr, addrSource: addrSource,
                        routeReason: routeReason, routeDetail: routeDetail, droppedFields: dropped, overheadBytes: overhead, overheadBasis: basis, sessionId: sessionId)
    }
}
