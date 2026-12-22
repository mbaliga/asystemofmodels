import XCTest
import X509
import SwiftASN1
#if canImport(CryptoKit)
import CryptoKit
#else
import Crypto
#endif
@testable import AsomMeshCore

/// The CI tier gets the leaf's public half from the keychain as a raw ANSI X9.63 point (`SecKeyCopyExternalRepresentation`), not as an SPKI. These pin that the certificate built
/// from such a point is well-formed DER with the right SubjectPublicKeyInfo, and the server-name rule behind hosted run 156308391157.
final class CiLeafAndServerNameTests: XCTestCase {
    func testALeafBuiltFromARawX963PointParsesWithTheRightSpki() throws {
        let nik = SoftwareNik(key: P256.Signing.PrivateKey())
        let keychainKey = P256.Signing.PrivateKey()
        let raw = [UInt8](keychainKey.publicKey.x963Representation)  // what SecKeyCopyExternalRepresentation returns for an EC public key
        XCTAssertEqual(raw.count, 65)
        XCTAssertEqual(raw[0], 0x04)
        let pub = try P256.Signing.PublicKey(x963Representation: raw)
        let spki = SpkiP256.encode(pub)
        XCTAssertEqual(spki.count, 91)
        let der = try Issuer.leafCertificate(nik: nik, leafSpki: spki, serial: [UInt8](repeating: 0x33, count: 16), nowEpochSec: 1_790_000_000)
        let cert = try Certificate(derEncoded: der)
        var ser = DER.Serializer(); try cert.publicKey.serialize(into: &ser)
        XCTAssertEqual(ser.serializedBytes, spki)
        XCTAssertEqual(Array(pub.derRepresentation), spki)
        let node = try Issuer.nodeCertificate(nik: nik, serial: [UInt8](repeating: 0x11, count: 16), createdEpochSec: 1_790_000_000)
        _ = try Certificate(derEncoded: node)
    }

    func testAServerNameThatIsOnlyTheDialledLiteralIsAcceptedAnyOtherIsRefused() {
        XCTAssertTrue(ServerNamePolicy.acceptable(reported: nil, dialedAddress: "192.168.64.17"))
        XCTAssertTrue(ServerNamePolicy.acceptable(reported: "192.168.64.17", dialedAddress: "192.168.64.17"))
        XCTAssertTrue(ServerNamePolicy.acceptable(reported: "[fe80::1]", dialedAddress: "fe80::1"))
        XCTAssertTrue(ServerNamePolicy.acceptable(reported: "FE80::1%en0", dialedAddress: "fe80::1"))
        XCTAssertFalse(ServerNamePolicy.acceptable(reported: "lender.local", dialedAddress: "192.168.64.17"))
        XCTAssertFalse(ServerNamePolicy.acceptable(reported: "10.0.0.1", dialedAddress: "192.168.64.17"))
    }
}
