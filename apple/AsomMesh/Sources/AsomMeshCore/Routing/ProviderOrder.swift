// Thin routing for the iOS requester (D17, OD-S3-10): the OWNER orders the providers, there is no scoring router and no tokenizer on this lane.
// Failover rules (S3_PLAN section on attempts): move to the next provider on a decline, on a lost peer, or when the first token is later than 8 s;
// at most 3 peer attempts per request; NO hedging (one attempt outstanding at a time); and never after the app has already received bytes of the answer
// (a stream that breaks after its first delivered byte ends with MESH_STREAM_INTERRUPTED, it is not spliced onto another peer).
// Reach monotonicity is the caller's: a request whose content reached a peer has reach >= peer whatever happens next.

public struct ProviderOrder: Sendable, Equatable {
    public private(set) var pins: [Pin]
    private var cooldownUntil: [String: Int64] = [:]
    private var ttftStrikes: [String: Int] = [:]

    public init(_ pins: [Pin] = []) {
        var seen = Set<String>()
        self.pins = pins.filter { seen.insert($0.nodeId).inserted }
    }

    /// First 5 minutes, doubled per repeat, capped at 60 minutes (S3_PLAN back-off), for a peer whose first token was late.
    public static let ttftBackoffBaseMs: Int64 = 300_000
    public static let ttftBackoffCapMs: Int64 = 3_600_000

    public mutating func add(_ pin: Pin) {
        if !pins.contains(where: { $0.nodeId == pin.nodeId }) { pins.append(pin) }
    }

    public mutating func remove(_ pin: Pin) {
        pins.removeAll { $0.nodeId == pin.nodeId }
        cooldownUntil[pin.nodeId] = nil
        ttftStrikes[pin.nodeId] = nil
    }

    /// Moves the provider at `from` so that it ends at `to` (the list's own indexes, as a drag in the UI gives them). Out-of-range indexes change nothing.
    public mutating func reorder(from: Int, to: Int) {
        guard pins.indices.contains(from), pins.indices.contains(to), from != to else { return }
        let p = pins.remove(at: from)
        pins.insert(p, at: to)
    }

    public mutating func move(_ pin: Pin, to index: Int) {
        guard let from = pins.firstIndex(where: { $0.nodeId == pin.nodeId }) else { return }
        reorder(from: from, to: min(max(0, index), pins.count - 1))
    }

    public func isCoolingDown(_ pin: Pin, nowMs: Int64) -> Bool { (cooldownUntil[pin.nodeId] ?? 0) > nowMs }

    /// A decline carries `retryAfterMs` (5 s ... 10 min on the wire): the peer is skipped until then.
    public mutating func noteDecline(_ pin: Pin, retryAfterMs: Int64, nowMs: Int64) {
        let until = nowMs + min(max(retryAfterMs, InferDecline.retryMin), InferDecline.retryMax)
        cooldownUntil[pin.nodeId] = max(cooldownUntil[pin.nodeId] ?? 0, until)
    }

    /// The first token came later than the budget: back off 5 min, doubled per repeat, capped at 60 min. A served attempt clears the strikes.
    public mutating func noteLateFirstToken(_ pin: Pin, nowMs: Int64) {
        let n = (ttftStrikes[pin.nodeId] ?? 0) + 1
        ttftStrikes[pin.nodeId] = n
        let factor = Int64(1) << Int64(min(n - 1, 10))
        cooldownUntil[pin.nodeId] = nowMs + min(ProviderOrder.ttftBackoffBaseMs * factor, ProviderOrder.ttftBackoffCapMs)
    }

    public mutating func noteServed(_ pin: Pin) {
        ttftStrikes[pin.nodeId] = nil
        cooldownUntil[pin.nodeId] = nil
    }

    /// The candidates for a request, in the owner's order: only providers the registry allows (`authorizeOutbound == allow`), not cooling down, and
    /// whose destination set is allowed by `isEligible` (the caller's policy: P contains peer, the peer's engine supports the body's fields, and so on).
    public func candidates(nowMs: Int64, registry: PeerRegistry, isEligible: (Pin) -> Bool = { _ in true }) -> [Pin] {
        pins.filter { pin in
            if case .allow = registry.authorizeOutbound(pin) {} else { return false }
            return !isCoolingDown(pin, nowMs: nowMs) && isEligible(pin)
        }
    }
}

/// How one peer attempt ended, as far as failover is concerned.
public enum AttemptEnd: Sendable, Equatable {
    case served
    case declined(retryAfterMs: Int64)
    /// The connection or the peer was lost, or the dial failed: `contentSent` says whether INFER_BODY had left.
    case lost(contentSent: Bool)
    case firstTokenLate
    case cancelledByApp
    case protocolError
}

public enum FailoverValue: String, Sendable {
    /// X-Asom-Failover: the next provider is tried because the previous one declined or could not be reached (no content was lost with it).
    case peerUnavailable = "peer-unavailable"
    /// X-Asom-Failover: the previous peer had the content and was lost or too slow.
    case peerLost = "peer-lost"
}

public enum NextStep: Sendable, Equatable {
    case tryNext(Pin, failover: FailoverValue?)
    case stop(StopReason)
}

public enum StopReason: String, Sendable {
    case served, cancelled, exhausted, attemptBudgetSpent, bytesAlreadyDelivered, protocolError
}

/// One request's walk down the owner's list. A value type: the caller keeps it between attempts. NO hedging: `begin` while an attempt is outstanding is a bug.
public struct FailoverRun: Sendable {
    public static let maxPeerAttempts = 3
    public static let firstTokenBudgetMs: Int64 = 8_000

    public private(set) var attempts: [Pin] = []
    private var tried = Set<String>()
    private var outstanding = false
    private var queue: [Pin]
    public private(set) var lastFailover: FailoverValue?

    public init(candidates: [Pin]) { queue = candidates }

    public var attemptCount: Int { attempts.count }

    /// The first provider, or nil when there is none.
    public mutating func begin() -> Pin? {
        precondition(!outstanding, "no hedging: one attempt at a time")
        guard attempts.count < FailoverRun.maxPeerAttempts, let next = queue.first(where: { !tried.contains($0.nodeId) }) else { return nil }
        tried.insert(next.nodeId)
        attempts.append(next)
        outstanding = true
        return next
    }

    /// What to do after the outstanding attempt ended. `deliveredBytesToApp` is whether the app has already received a byte of the answer.
    public mutating func end(_ end: AttemptEnd, deliveredBytesToApp: Bool, order: inout ProviderOrder, nowMs: Int64) -> NextStep {
        precondition(outstanding, "no attempt is outstanding")
        outstanding = false
        let pin = attempts[attempts.count - 1]
        var failover: FailoverValue?
        switch end {
        case .served:
            order.noteServed(pin)
            return .stop(.served)
        case .cancelledByApp: return .stop(.cancelled)
        case .protocolError:
            // A peer that breaks the protocol is not retried on this request, but the request may still go to the next provider before any byte was delivered.
            failover = .peerLost
        case let .declined(retry):
            order.noteDecline(pin, retryAfterMs: retry, nowMs: nowMs)
            failover = .peerUnavailable
        case let .lost(contentSent):
            failover = contentSent ? .peerLost : .peerUnavailable
        case .firstTokenLate:
            order.noteLateFirstToken(pin, nowMs: nowMs)
            failover = .peerLost
        }
        if deliveredBytesToApp { return .stop(.bytesAlreadyDelivered) }
        if attempts.count >= FailoverRun.maxPeerAttempts { return .stop(.attemptBudgetSpent) }
        guard let next = queue.first(where: { !tried.contains($0.nodeId) }) else { return .stop(.exhausted) }
        lastFailover = failover
        return .tryNext(next, failover: failover)
    }
}
