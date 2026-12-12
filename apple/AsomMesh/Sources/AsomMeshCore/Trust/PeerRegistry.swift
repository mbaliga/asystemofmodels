// The peer registry of trust.md 4.7 as a state machine over a PeerStore. Only the listed transitions exist; every local one needs a local action
// (a method call here). A network event can reach onNetworkEvent only, which never changes a row. Everything unreadable, absent, corrupt or
// unrecognised denies (law L5). A change is durable before any listener hears of it.
import Foundation

public enum PeerStatus: String, Sendable { case paired = "PAIRED", suspended = "SUSPENDED", revoked = "REVOKED" }

/// The `status` column of trust.md 4.7: 2 PAIRED, 3 REVOKED, 4 SUSPENDED. Any other value is corrupt and denies.
public enum StatusCodes {
    public static let paired = 2, revoked = 3, suspended = 4
    public static func decode(_ raw: Int) -> PeerStatus? {
        switch raw {
        case paired: return .paired
        case revoked: return .revoked
        case suspended: return .suspended
        default: return nil
        }
    }
    public static func encode(_ s: PeerStatus) -> Int {
        switch s {
        case .paired: return paired
        case .revoked: return revoked
        case .suspended: return suspended
        }
    }
}

public enum PeerClass: String, Sendable { case own, other }
public enum RouteCeiling: String, Sendable { case d1 = "D1", d2 = "D2" }
public enum GoawayReasonRow: String, Sendable { case revoked, suspended }

/// One persisted row, in the raw column types of trust.md 4.7 so that a corrupt value can exist and be tested.
public struct StoredRow: Sendable, Equatable {
    public var pin: Pin
    public var label: String
    public var platform: String
    public var clazz: String
    public var status: Int
    public var inboundScopesJson: String
    public var routeEnabled: Int
    public var routeCeiling: String
    public var pairTranscript: [UInt8]?
    public var confirmedByPeer: Bool
    public var statusReason: String
    public var statusChangedAt: Int64

    public init(pin: Pin, label: String, platform: String, clazz: String, status: Int, inboundScopesJson: String, routeEnabled: Int, routeCeiling: String,
                pairTranscript: [UInt8]?, confirmedByPeer: Bool, statusReason: String, statusChangedAt: Int64) {
        self.pin = pin; self.label = label; self.platform = platform; self.clazz = clazz; self.status = status; self.inboundScopesJson = inboundScopesJson
        self.routeEnabled = routeEnabled; self.routeCeiling = routeCeiling; self.pairTranscript = pairTranscript; self.confirmedByPeer = confirmedByPeer
        self.statusReason = statusReason; self.statusChangedAt = statusChangedAt
    }
}

public enum StoreRead: Sendable {
    case present(StoredRow)
    case absent
    case unreadable
}

/// The DAO behind the registry. `write` and `delete` report whether the change is durable.
public protocol PeerStore: Sendable {
    func read(_ pin: Pin) throws -> StoreRead
    func write(_ row: StoredRow) throws -> Bool
    func delete(_ pin: Pin) throws -> Bool
    func pins() -> [Pin]
}

/// An in-memory store with fault injection, for tests.
public final class InMemoryPeerStore: PeerStore, @unchecked Sendable {
    private let lock = NSLock()
    private var rows: [String: StoredRow] = [:]
    private var order: [String] = []
    private var unreadable = Set<String>()
    private var _failReads = false, _failWrites = false

    public init() {}
    public var failReads: Bool { get { lock.withLock { _failReads } } set { lock.withLock { _failReads = newValue } } }
    public var failWrites: Bool { get { lock.withLock { _failWrites } } set { lock.withLock { _failWrites = newValue } } }

    public func read(_ pin: Pin) throws -> StoreRead {
        lock.withLock {
            if _failReads || unreadable.contains(pin.nodeId) { return .unreadable }
            if let r = rows[pin.nodeId] { return .present(r) }
            return .absent
        }
    }
    public func write(_ row: StoredRow) throws -> Bool {
        lock.withLock {
            if _failWrites { return false }
            if rows[row.pin.nodeId] == nil { order.append(row.pin.nodeId) }
            rows[row.pin.nodeId] = row
            return true
        }
    }
    public func delete(_ pin: Pin) throws -> Bool {
        lock.withLock {
            if _failWrites { return false }
            rows[pin.nodeId] = nil
            order.removeAll { $0 == pin.nodeId }
            return true
        }
    }
    public func pins() -> [Pin] { lock.withLock { order.compactMap { rows[$0]?.pin } } }
    public func markUnreadable(_ pin: Pin) { lock.withLock { _ = unreadable.insert(pin.nodeId) } }
    /// Plants a row exactly as given (including a status or scopes value the code does not know).
    public func plant(_ row: StoredRow) {
        lock.withLock {
            if rows[row.pin.nodeId] == nil { order.append(row.pin.nodeId) }
            rows[row.pin.nodeId] = row
        }
    }
}

public final class PairingCeremony: @unchecked Sendable {
    public let pin: Pin
    public let label: String
    public let platform: String
    public let clazz: PeerClass
    public let transcript: [UInt8]
    public let grantedInbound: Set<Scope>
    public private(set) var localApproved = false
    public private(set) var remoteApproved = false

    public init(pin: Pin, label: String, platform: String, clazz: PeerClass, transcript: [UInt8], grantedInbound: Set<Scope>) {
        self.pin = pin; self.label = label; self.platform = platform; self.clazz = clazz; self.transcript = transcript; self.grantedInbound = grantedInbound
    }
    /// The local user's approval: the only thing that can make a ceremony committable (law L1).
    public func localApprove() { localApproved = true }
    /// The peer's approval, learned from a message. It cannot commit anything by itself.
    public func remoteApprove() { remoteApproved = true }
}

public enum RegistryRefusal: String, Sendable {
    case localApprovalRequired = "LOCAL_APPROVAL_REQUIRED", remoteApprovalRequired = "REMOTE_APPROVAL_REQUIRED", pairExists = "PAIR_EXISTS"
    case revokedCannotRepair = "REVOKED_CANNOT_REPAIR", notFound = "NOT_FOUND", notPaired = "NOT_PAIRED", notSuspended = "NOT_SUSPENDED", notRevoked = "NOT_REVOKED"
    case classOtherNotInMesh1 = "CLASS_OTHER_NOT_IN_MESH1", notCorrupt = "NOT_CORRUPT", badTranscript = "BAD_TRANSCRIPT", storeUnreadable = "STORE_UNREADABLE"
    case storeWriteFailed = "STORE_WRITE_FAILED", corruptRow = "CORRUPT_ROW", networkTransitionRetired = "NETWORK_TRANSITION_RETIRED", revokedRow = "REVOKED_ROW"
    /// A write threw and the row could not be read back, so it is not known whether the change is in place.
    case storeOutcomeUnknown = "STORE_OUTCOME_UNKNOWN"
}

public struct StatusChange: Sendable, Equatable {
    public let pin: Pin
    public let from: PeerStatus?
    public let to: PeerStatus?
    public let goaway: GoawayReasonRow?
    public let outcomeUnknown: Bool
    public init(pin: Pin, from: PeerStatus?, to: PeerStatus?, goaway: GoawayReasonRow?, outcomeUnknown: Bool = false) {
        self.pin = pin; self.from = from; self.to = to; self.goaway = goaway; self.outcomeUnknown = outcomeUnknown
    }
}

public enum RegistryResult: Sendable, Equatable {
    case changed(StatusChange)
    case updated
    case refused(RegistryRefusal)
}

public enum NetworkEvent: Sendable {
    case revocationHint(from: Pin, target: Pin)
    case revokeNotice(from: Pin)
    case statusClaim(pin: Pin, claimed: PeerStatus)
    case pairMessage(pin: Pin)
}

public enum DenyReason: String, Sendable {
    case noRow = "NO_ROW", unreadable = "UNREADABLE", unknownStatus = "UNKNOWN_STATUS", notPaired = "NOT_PAIRED", unreadableScopes = "UNREADABLE_SCOPES"
    case unknownScope = "UNKNOWN_SCOPE", scopeNotGranted = "SCOPE_NOT_GRANTED", routingDisabled = "ROUTING_DISABLED", unknownCeiling = "UNKNOWN_CEILING", unknownClass = "UNKNOWN_CLASS"
}

public enum AuthDecision: Sendable, Equatable {
    case allow
    case deny(DenyReason)
}

public enum OutboundDecision: Sendable, Equatable {
    case allow(RouteCeiling)
    case deny(DenyReason)
}

public enum SessionDecision: Sendable, Equatable {
    case keep
    case goaway(GoawayReasonRow)
}

/// What the registry says about a pin. Anything that is not a clean, known row is a denial in every mode.
public enum StatusLookup: Sendable, Equatable {
    case absent
    case known(PeerStatus)
    case corrupt(Int)
    case unreadable
}

public final class PeerRegistry: @unchecked Sendable {
    private let store: PeerStore
    private let mutation = NSRecursiveLock()
    private var listeners: [@Sendable (StatusChange) throws -> Void] = []
    public private(set) var listenerErrors = 0

    public init(_ store: PeerStore) { self.store = store }

    public func addListener(_ l: @escaping @Sendable (StatusChange) throws -> Void) { mutation.withLock { listeners.append(l) } }

    private enum Loaded {
        case row(StoredRow, PeerStatus)
        case absent
        case unreadable
        case corrupt(raw: Int, stored: StoredRow, from: PeerStatus?, badClass: Bool)
    }

    private func load(_ pin: Pin) -> Loaded {
        do {
            switch try store.read(pin) {
            case .absent: return .absent
            case .unreadable: return .unreadable
            case let .present(row):
                guard let status = StatusCodes.decode(row.status) else { return .corrupt(raw: row.status, stored: row, from: nil, badClass: false) }
                if status != .revoked && row.clazz != PeerClass.own.rawValue { return .corrupt(raw: row.status, stored: row, from: status, badClass: true) }
                return .row(row, status)
            }
        } catch { return .unreadable }
    }

    private func refuse(_ c: RegistryRefusal) -> RegistryResult { .refused(c) }

    private func notify(_ c: StatusChange) {
        for l in listeners {
            do { try l(c) } catch { listenerErrors += 1 }
        }
    }

    private enum Write { case durable, notDurable, unknown }

    private func persist(_ row: StoredRow) -> Write {
        var reported: Bool?
        do { reported = try store.write(row) } catch { reported = nil }
        if let r = reported { return r ? .durable : .notDurable }
        switch readBack(row.pin) {
        case .unreadable: return .unknown
        case .absent: return .notDurable
        case let .present(r): return sameState(r, row) ? .durable : .notDurable
        }
    }

    private func deletePersisted(_ pin: Pin) -> Write {
        var reported: Bool?
        do { reported = try store.delete(pin) } catch { reported = nil }
        if let r = reported { return r ? .durable : .notDurable }
        switch readBack(pin) {
        case .unreadable: return .unknown
        case .absent: return .durable
        case .present: return .notDurable
        }
    }

    private func readBack(_ pin: Pin) -> StoreRead { (try? store.read(pin)) ?? .unreadable }

    private func sameState(_ a: StoredRow, _ b: StoredRow) -> Bool { a == b }

    public func statusLookup(_ pin: Pin) -> StatusLookup {
        switch load(pin) {
        case .absent: return .absent
        case .unreadable: return .unreadable
        case let .corrupt(raw, _, _, _): return .corrupt(raw)
        case let .row(_, s): return .known(s)
        }
    }

    // MARK: transitions (trust.md 4.7)

    /// (absent) to PAIRED: a completed ceremony with the LOCAL user's approval and the peer's. A revoked pin cannot re-pair until it is forgotten.
    public func commitPairing(_ c: PairingCeremony, nowMs: Int64) -> RegistryResult {
        mutation.withLock {
            if !c.localApproved { return refuse(.localApprovalRequired) }
            if !c.remoteApproved { return refuse(.remoteApprovalRequired) }
            if c.clazz != .own { return refuse(.classOtherNotInMesh1) }
            if c.transcript.count != 32 { return refuse(.badTranscript) }
            switch load(c.pin) {
            case .absent: break
            case .unreadable: return refuse(.storeUnreadable)
            case .corrupt: return refuse(.corruptRow)
            case let .row(_, s): return refuse(s == .revoked ? .revokedCannotRepair : .pairExists)
            }
            let row = StoredRow(pin: c.pin, label: c.label, platform: c.platform, clazz: c.clazz.rawValue, status: StatusCodes.paired,
                                inboundScopesJson: PeerRegistry.encodeScopes(c.grantedInbound), routeEnabled: 0, routeCeiling: RouteCeiling.d1.rawValue,
                                pairTranscript: c.transcript, confirmedByPeer: false, statusReason: "user", statusChangedAt: nowMs)
            switch persist(row) {
            case .notDurable: return refuse(.storeWriteFailed)
            case .unknown: return refuse(.storeOutcomeUnknown)
            case .durable: break
            }
            let change = StatusChange(pin: c.pin, from: nil, to: .paired, goaway: nil)
            notify(change)
            return .changed(change)
        }
    }

    private func transition(_ pin: Pin, from: Set<PeerStatus>, to: PeerStatus, wrong: RegistryRefusal, goaway: GoawayReasonRow?, reason: String, nowMs: Int64,
                            corruptOnly: Bool = false) -> RegistryResult {
        mutation.withLock {
            var corrupt = false
            let stored: StoredRow
            let was: PeerStatus?
            switch load(pin) {
            case .absent: return refuse(.notFound)
            case .unreadable: return refuse(.storeUnreadable)
            case let .corrupt(_, s, f, _):
                if !corruptOnly { return refuse(.corruptRow) }
                corrupt = true
                stored = s
                was = f
            case let .row(s, st):
                if corruptOnly { return refuse(.notCorrupt) }
                if !from.contains(st) { return refuse(wrong) }
                stored = s
                was = st
            }
            let leaving = was == .paired || (corrupt && was == nil)
            var row = stored
            row.status = StatusCodes.encode(to)
            row.statusReason = corrupt ? "user-corrupt" : reason
            row.statusChangedAt = nowMs
            switch persist(row) {
            case .notDurable: return refuse(.storeWriteFailed)
            case .unknown:
                if leaving && to != .paired { notify(StatusChange(pin: pin, from: was, to: to, goaway: .suspended, outcomeUnknown: true)) }
                return refuse(.storeOutcomeUnknown)
            case .durable: break
            }
            let change = StatusChange(pin: pin, from: was, to: to, goaway: leaving ? goaway : nil)
            notify(change)
            return .changed(change)
        }
    }

    public func pause(_ pin: Pin, nowMs: Int64) -> RegistryResult { transition(pin, from: [.paired], to: .suspended, wrong: .notPaired, goaway: .suspended, reason: "user", nowMs: nowMs) }
    public func restore(_ pin: Pin, nowMs: Int64) -> RegistryResult { transition(pin, from: [.suspended], to: .paired, wrong: .notSuspended, goaway: nil, reason: "user-restore", nowMs: nowMs) }
    public func revoke(_ pin: Pin, nowMs: Int64) -> RegistryResult { transition(pin, from: [.paired, .suspended], to: .revoked, wrong: .revokedRow, goaway: .revoked, reason: "user", nowMs: nowMs) }
    /// A row that cannot be trusted to REVOKED: the user's explicit "Remove this unreadable peer". It only ever lowers trust.
    public func revokeCorrupt(_ pin: Pin, nowMs: Int64) -> RegistryResult {
        transition(pin, from: [], to: .revoked, wrong: .revokedRow, goaway: .revoked, reason: "user", nowMs: nowMs, corruptOnly: true)
    }

    /// REVOKED to absent: only the user's Forget, and only for a revoked row.
    public func forget(_ pin: Pin) -> RegistryResult {
        mutation.withLock {
            let status: PeerStatus
            switch load(pin) {
            case .absent: return refuse(.notFound)
            case .unreadable: return refuse(.storeUnreadable)
            case .corrupt: return refuse(.corruptRow)
            case let .row(_, s): status = s
            }
            if status != .revoked { return refuse(.notRevoked) }
            switch deletePersisted(pin) {
            case .notDurable: return refuse(.storeWriteFailed)
            case .unknown: return refuse(.storeOutcomeUnknown)
            case .durable: break
            }
            let change = StatusChange(pin: pin, from: .revoked, to: nil, goaway: nil)
            notify(change)
            return .changed(change)
        }
    }

    public func setInboundScopes(_ pin: Pin, _ scopes: Set<Scope>) -> RegistryResult { update(pin) { var r = $0; r.inboundScopesJson = PeerRegistry.encodeScopes(scopes); return r } }

    public func setRoute(_ pin: Pin, enabled: Bool, ceiling: RouteCeiling) -> RegistryResult {
        update(pin) { var r = $0; r.routeEnabled = enabled ? 1 : 0; r.routeCeiling = ceiling.rawValue; return r }
    }

    private func update(_ pin: Pin, _ f: (StoredRow) -> StoredRow) -> RegistryResult {
        mutation.withLock {
            let row: StoredRow
            let status: PeerStatus
            switch load(pin) {
            case .absent: return refuse(.notFound)
            case .unreadable: return refuse(.storeUnreadable)
            case .corrupt: return refuse(.corruptRow)
            case let .row(r, s): row = r; status = s
            }
            if status == .revoked { return refuse(.revokedRow) }
            switch persist(f(row)) {
            case .durable: return .updated
            case .notDurable: return refuse(.storeWriteFailed)
            case .unknown: return refuse(.storeOutcomeUnknown)
            }
        }
    }

    /// No message reaches PAIRED or any other status (R3). A revoke notice is only noted: it cannot change trust in either direction.
    public func onNetworkEvent(_ e: NetworkEvent) -> RegistryResult {
        switch e {
        case .revokeNotice, .pairMessage: return .updated
        case .revocationHint, .statusClaim: return refuse(.networkTransitionRetired)
        }
    }

    // MARK: reads, per frame

    public func authorize(_ pin: Pin, scope: String) -> AuthDecision {
        let row: StoredRow
        let status: PeerStatus
        switch load(pin) {
        case .absent: return .deny(.noRow)
        case .unreadable: return .deny(.unreadable)
        case let .corrupt(_, _, _, badClass): return .deny(badClass ? .unknownClass : .unknownStatus)
        case let .row(r, s): row = r; status = s
        }
        if status != .paired { return .deny(.notPaired) }
        guard let granted = PeerRegistry.decodeScopes(row.inboundScopesJson) else { return .deny(.unreadableScopes) }
        guard let s = Scope(rawValue: scope) else { return .deny(.unknownScope) }
        return granted.contains(s) ? .allow : .deny(.scopeNotGranted)
    }

    /// May my router place work on this peer (`routeEnabled`) and up to which data class.
    public func authorizeOutbound(_ pin: Pin) -> OutboundDecision {
        let row: StoredRow
        let status: PeerStatus
        switch load(pin) {
        case .absent: return .deny(.noRow)
        case .unreadable: return .deny(.unreadable)
        case let .corrupt(_, _, _, badClass): return .deny(badClass ? .unknownClass : .unknownStatus)
        case let .row(r, s): row = r; status = s
        }
        if status != .paired { return .deny(.notPaired) }
        if row.routeEnabled != 1 { return .deny(.routingDisabled) }
        guard let c = RouteCeiling(rawValue: row.routeCeiling) else { return .deny(.unknownCeiling) }
        return .allow(c)
    }

    /// The scopes a `HELLO_ACK` may list as granted: those of a clean PAIRED row, in the fixed order infer, manifest, state.
    public func granted(_ pin: Pin) -> [Scope] {
        guard case let .row(row, status) = load(pin), status == .paired, let g = PeerRegistry.decodeScopes(row.inboundScopesJson) else { return [] }
        return [Scope.infer, .manifest, .state].filter { g.contains($0) }
    }

    /// What to do with an open session of this peer, re-evaluated from the current row.
    public func sessionDecision(_ pin: Pin) -> SessionDecision {
        switch load(pin) {
        case .absent: return .goaway(.revoked)
        case .unreadable, .corrupt: return .goaway(.suspended)
        case let .row(_, s):
            switch s {
            case .paired: return .keep
            case .suspended: return .goaway(.suspended)
            case .revoked: return .goaway(.revoked)
            }
        }
    }

    /// All pins with a row (for the provider list).
    public func pins() -> [Pin] { store.pins() }

    public func row(_ pin: Pin) -> StoredRow? {
        if case let .present(r) = readBack(pin) { return r }
        return nil
    }

    public static func encodeScopes(_ s: Set<Scope>) -> String {
        let ordered = [Scope.infer, .manifest, .state].filter { s.contains($0) }
        return "[" + ordered.map { "\"\($0.rawValue)\"" }.joined(separator: ",") + "]"
    }

    /// The scopes of a JSON array text, or nil for anything that is not a strict array of known scope names without repeats.
    public static func decodeScopes(_ text: String) -> Set<Scope>? {
        guard case let .success(v) = StrictJSON.parse(Array(text.utf8)), let items = v.elements else { return nil }
        var out = Set<Scope>()
        for item in items {
            guard let s = item.stringValue, let sc = Scope(rawValue: s) else { return nil }
            if !out.insert(sc).inserted { return nil }
        }
        return out
    }
}
