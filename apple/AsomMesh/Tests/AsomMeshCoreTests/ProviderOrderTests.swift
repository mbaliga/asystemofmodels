import XCTest
@testable import AsomMeshCore

/// D17 thin routing: the owner orders the providers; failover on decline, loss and a late first token; at most 3 peer attempts; no hedging.
final class ProviderOrderTests: XCTestCase {
    private let now: Int64 = 1_790_000_000_000
    private func p(_ n: UInt8) -> Pin { testPin(n) }

    private func pairedRegistry(_ pins: [Pin], routeEnabled: Bool = true) -> PeerRegistry {
        let r = PeerRegistry(InMemoryPeerStore())
        for pin in pins {
            let c = PairingCeremony(pin: pin, label: "peer", platform: "linux", clazz: .own, transcript: [UInt8](repeating: 1, count: 32), grantedInbound: [])
            c.localApprove(); c.remoteApprove()
            _ = r.commitPairing(c, nowMs: now)
            if routeEnabled { _ = r.setRoute(pin, enabled: true, ceiling: .d1) }
        }
        return r
    }

    func testTheOrderIsTheOwnersAndDuplicatesAreDropped() {
        let o = ProviderOrder([p(3), p(1), p(2), p(1)])
        XCTAssertEqual(o.pins.map { $0.nodeId }, [p(3), p(1), p(2)].map { $0.nodeId })
    }

    func testReorderMovesOneProvider() {
        var o = ProviderOrder([p(1), p(2), p(3)])
        o.reorder(from: 2, to: 0)
        XCTAssertEqual(o.pins.map { $0.nodeId }, [p(3), p(1), p(2)].map { $0.nodeId })
        o.reorder(from: 0, to: 9)  // out of range: unchanged
        XCTAssertEqual(o.pins.map { $0.nodeId }, [p(3), p(1), p(2)].map { $0.nodeId })
        o.move(p(2), to: 0)
        XCTAssertEqual(o.pins.first?.nodeId, p(2).nodeId)
    }

    func testCandidatesKeepOrderAndRequireRoutingAndAPairedRow() {
        let reg = pairedRegistry([p(1), p(2)])
        _ = reg.setRoute(p(2), enabled: false, ceiling: .d1)
        let o = ProviderOrder([p(2), p(3), p(1)])  // p(3) is not paired at all
        XCTAssertEqual(o.candidates(nowMs: now, registry: reg).map { $0.nodeId }, [p(1).nodeId])
    }

    func testASuspendedOrRevokedPeerIsNeverACandidate() {
        let reg = pairedRegistry([p(1), p(2)])
        _ = reg.pause(p(1), nowMs: now)
        _ = reg.revoke(p(2), nowMs: now)
        XCTAssertTrue(ProviderOrder([p(1), p(2)]).candidates(nowMs: now, registry: reg).isEmpty)
    }

    func testTheCallersPolicyFiltersCandidates() {
        let reg = pairedRegistry([p(1), p(2)])
        let c = ProviderOrder([p(1), p(2)]).candidates(nowMs: now, registry: reg) { $0.nodeId == self.p(2).nodeId }
        XCTAssertEqual(c.map { $0.nodeId }, [p(2).nodeId])
    }

    func testADeclineCoolsThePeerDownForItsRetryAfter() {
        let reg = pairedRegistry([p(1), p(2)])
        var o = ProviderOrder([p(1), p(2)])
        o.noteDecline(p(1), retryAfterMs: 20_000, nowMs: now)
        XCTAssertEqual(o.candidates(nowMs: now + 19_999, registry: reg).map { $0.nodeId }, [p(2).nodeId])
        XCTAssertEqual(o.candidates(nowMs: now + 20_000, registry: reg).count, 2)
    }

    func testADeclineRetryAfterIsClampedToTheWireRange() {
        var o = ProviderOrder([p(1)])
        o.noteDecline(p(1), retryAfterMs: 1, nowMs: now)
        XCTAssertTrue(o.isCoolingDown(p(1), nowMs: now + 4_999))
        XCTAssertFalse(o.isCoolingDown(p(1), nowMs: now + 5_000))
        o.noteDecline(p(1), retryAfterMs: 99_999_999, nowMs: now)
        XCTAssertTrue(o.isCoolingDown(p(1), nowMs: now + 599_999))
        XCTAssertFalse(o.isCoolingDown(p(1), nowMs: now + 600_000))
    }

    func testLateFirstTokenBacksOffFiveMinutesDoubledAndCappedAtAnHour() {
        var o = ProviderOrder([p(1)])
        var expected: Int64 = 300_000
        for _ in 0..<6 {
            o.noteLateFirstToken(p(1), nowMs: now)
            XCTAssertTrue(o.isCoolingDown(p(1), nowMs: now + expected - 1))
            XCTAssertFalse(o.isCoolingDown(p(1), nowMs: now + expected))
            expected = min(expected * 2, 3_600_000)
        }
    }

    func testAServedAttemptClearsTheStrikes() {
        var o = ProviderOrder([p(1)])
        o.noteLateFirstToken(p(1), nowMs: now)
        o.noteServed(p(1))
        XCTAssertFalse(o.isCoolingDown(p(1), nowMs: now))
    }

    func testFailoverWalksTheListInOrderAndReportsWhyItMoved() {
        var o = ProviderOrder([p(1), p(2), p(3)])
        var run = FailoverRun(candidates: o.pins)
        XCTAssertEqual(run.begin()?.nodeId, p(1).nodeId)
        let step1 = run.end(.declined(retryAfterMs: 5_000), deliveredBytesToApp: false, order: &o, nowMs: now)
        XCTAssertEqual(step1, .tryNext(p(2), failover: .peerUnavailable))
        XCTAssertEqual(run.begin()?.nodeId, p(2).nodeId)
        let step2 = run.end(.lost(contentSent: true), deliveredBytesToApp: false, order: &o, nowMs: now)
        XCTAssertEqual(step2, .tryNext(p(3), failover: .peerLost))
        XCTAssertEqual(run.begin()?.nodeId, p(3).nodeId)
        XCTAssertEqual(run.end(.served, deliveredBytesToApp: true, order: &o, nowMs: now), .stop(.served))
    }

    func testAtMostThreePeerAttempts() {
        var o = ProviderOrder([p(1), p(2), p(3), p(4), p(5)])
        var run = FailoverRun(candidates: o.pins)
        for _ in 0..<2 {
            XCTAssertNotNil(run.begin())
            if case .stop = run.end(.lost(contentSent: false), deliveredBytesToApp: false, order: &o, nowMs: now) { return XCTFail("stopped early") }
        }
        XCTAssertNotNil(run.begin())
        XCTAssertEqual(run.end(.lost(contentSent: false), deliveredBytesToApp: false, order: &o, nowMs: now), .stop(.attemptBudgetSpent))
        XCTAssertNil(run.begin(), "a fourth attempt is never started")
        XCTAssertEqual(run.attemptCount, 3)
    }

    func testExhaustionWhenTheListIsShorterThanTheBudget() {
        var o = ProviderOrder([p(1), p(2)])
        var run = FailoverRun(candidates: o.pins)
        _ = run.begin()
        _ = run.end(.declined(retryAfterMs: 5_000), deliveredBytesToApp: false, order: &o, nowMs: now)
        _ = run.begin()
        XCTAssertEqual(run.end(.declined(retryAfterMs: 5_000), deliveredBytesToApp: false, order: &o, nowMs: now), .stop(.exhausted))
    }

    func testNoFailoverOnceTheAppHasReceivedAByte() {
        var o = ProviderOrder([p(1), p(2)])
        var run = FailoverRun(candidates: o.pins)
        _ = run.begin()
        XCTAssertEqual(run.end(.lost(contentSent: true), deliveredBytesToApp: true, order: &o, nowMs: now), .stop(.bytesAlreadyDelivered),
                       "a stream that breaks after its first delivered byte is MESH_STREAM_INTERRUPTED, never spliced onto another peer")
    }

    func testALateFirstTokenMovesOnAndCoolsThePeer() {
        var o = ProviderOrder([p(1), p(2)])
        var run = FailoverRun(candidates: o.pins)
        _ = run.begin()
        XCTAssertEqual(run.end(.firstTokenLate, deliveredBytesToApp: false, order: &o, nowMs: now), .tryNext(p(2), failover: .peerLost))
        XCTAssertTrue(o.isCoolingDown(p(1), nowMs: now + 1))
    }

    func testAnAppCancelStopsWithoutFailover() {
        var o = ProviderOrder([p(1), p(2)])
        var run = FailoverRun(candidates: o.pins)
        _ = run.begin()
        XCTAssertEqual(run.end(.cancelledByApp, deliveredBytesToApp: false, order: &o, nowMs: now), .stop(.cancelled))
    }

    func testAPeerWithoutContentLostIsPeerUnavailableNotPeerLost() {
        var o = ProviderOrder([p(1), p(2)])
        var run = FailoverRun(candidates: o.pins)
        _ = run.begin()
        XCTAssertEqual(run.end(.lost(contentSent: false), deliveredBytesToApp: false, order: &o, nowMs: now), .tryNext(p(2), failover: .peerUnavailable))
    }

    func testAProtocolBreakIsNeverRetriedOnTheSamePeerWithinARequest() {
        var o = ProviderOrder([p(1)])
        var run = FailoverRun(candidates: o.pins)
        _ = run.begin()
        XCTAssertEqual(run.end(.protocolError, deliveredBytesToApp: false, order: &o, nowMs: now), .stop(.exhausted))
        XCTAssertNil(run.begin())
    }

    func testRemoveForgetsTheCooldown() {
        var o = ProviderOrder([p(1)])
        o.noteLateFirstToken(p(1), nowMs: now)
        o.remove(p(1))
        o.add(p(1))
        XCTAssertFalse(o.isCoolingDown(p(1), nowMs: now))
    }

    func testAnEmptyCandidateListNeverStartsAnAttempt() {
        var run = FailoverRun(candidates: [])
        XCTAssertNil(run.begin())
    }
}
