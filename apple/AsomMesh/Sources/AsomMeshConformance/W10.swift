// W10: destination eligibility (trust 6.6 / R41-T-06), core/mesh/src/testFixtures/resources/conformance/W10-dest-eligibility.json (oracle: self, new in S3).
// The two vectors that name the loopback-permitting policy run only when the caller supplies it (the test target, through its @testable import).
import AsomMeshCore
import Foundation

public struct W10: Family {
    public let loopback: AddressPolicy?
    public init(loopback: AddressPolicy? = nil) { self.loopback = loopback }
    public let name = "W10"
    public let files = ["core/mesh/src/testFixtures/resources/conformance/W10-dest-eligibility.json"]

    public func observe(_ v: Vector) throws -> Observed {
        guard v.kind == "dest" else { throw LawViolation("unknown W10 kind") }
        let policy: AddressPolicy
        switch try v.input.str("policy") {
        case "MESH": policy = .mesh
        case "MESH_PLUS_LOOPBACK_FOR_TESTS":
            guard let lb = loopback else { throw NotImplemented("the loopback-permitting policy exists only behind @testable import (test target); production has no loopback path") }
            policy = lb
        default: throw LawViolation("unknown policy")
        }
        guard let src = EndpointSource(rawValue: try v.input.str("source")) else { throw LawViolation("unknown source") }
        let r = DestinationEligibility.check(addr: try v.input.str("addr"), port: Int(try v.input.int("port")), source: src, overlaySelected: try v.input.bool("overlaySelected"), policy: policy)
        switch r {
        case .eligible: return .ok(js("Eligible"))
        case let .refused(code): return .reject(code)
        }
    }
}
