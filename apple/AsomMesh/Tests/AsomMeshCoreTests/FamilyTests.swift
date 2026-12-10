// Runs the lab's conformance families read in place (lab/conformance, core/mesh testFixtures): W04 S-role, W05, W06, W07 requester subset,
// W10 and L02 requester rows. LAB, oracle: self. Cross-lane agreement with the JVM lane is NOT independence.
import XCTest
@testable import AsomMeshCore
@testable import AsomMeshConformance

final class FamilyTests: XCTestCase {
    /// The test-only loopback policy: reachable only through this `@testable import`.
    static let loopback = AddressPolicy.meshPlusLoopbackForTests()

    private func runFamily(_ name: String, minPass: Int) throws {
        let fam = Runner.families(loopback: FamilyTests.loopback).first { $0.name == name }!
        let r = try Runner.run(fam)
        print("family \(r.family): \(r.total) vectors, \(r.pass) pass, \(r.fail) fail, \(r.notImplemented) not-implemented, oracle: self")
        for f in r.failures.prefix(40) { print("  FAIL \(f)") }
        XCTAssertEqual(r.fail, 0, "\(name) failures: \(r.failures.prefix(10))")
        XCTAssertGreaterThanOrEqual(r.pass, minPass, "\(name) must not silently shrink")
        XCTAssertEqual(r.pass + r.notImplemented + r.fail, r.total)
    }

    func testW06() throws { try runFamily("W06", minPass: 1) }
    func testW07() throws { try runFamily("W07", minPass: 102) }
    func testW10() throws { try runFamily("W10", minPass: 39) }
    func testW05() throws { try runFamily("W05", minPass: 1) }
    func testL02() throws { try runFamily("L02", minPass: 1) }
    func testW04() throws { try runFamily("W04", minPass: 1) }
}
