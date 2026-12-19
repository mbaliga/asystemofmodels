import XCTest
import X509
import SwiftASN1
#if canImport(CryptoKit)
import CryptoKit
#else
import Crypto
#endif
@testable import AsomMeshCore

/// A software NIK, for tests only (a device uses the Secure Enclave or a Keychain key).
struct SoftwareNik: NikSigner {
    let key: P256.Signing.PrivateKey
    let keyTier = KeyTier.file
    var spki: [UInt8] { SpkiP256.encode(key.publicKey) }
    func signRaw(_ message: [UInt8]) throws -> [UInt8] { Array(try key.signature(for: message).rawRepresentation) }
}

final class IdentityAndNormaliserTests: XCTestCase {
    private let now: Int64 = 1_790_000_000

    private func chain() throws -> (nik: SoftwareNik, leafKey: P256.Signing.PrivateKey, node: [UInt8], leaf: [UInt8]) {
        let nik = SoftwareNik(key: P256.Signing.PrivateKey())
        let leafKey = P256.Signing.PrivateKey()
        let serial1 = [UInt8](repeating: 0x11, count: 16), serial2 = [UInt8](repeating: 0x22, count: 16)
        let node = try Issuer.nodeCertificate(nik: nik, serial: serial1, createdEpochSec: now)
        let leaf = try Issuer.leafCertificate(nik: nik, leafSpki: SpkiP256.encode(leafKey.publicKey), serial: serial2, nowEpochSec: now)
        return (nik, leafKey, node, leaf)
    }

    func testAnIssuedChainIsAcceptedByTheVerifierInEveryExpectedMode() throws {
        let c = try chain()
        let pin = c.nik.pin
        let registry: (Pin) -> StatusLookup = { $0.nodeId == pin.nodeId ? .known(.paired) : .absent }
        let verdict = PeerChainVerifier.verify(chain: [c.leaf, c.node], mode: .expectPaired(pin), nowEpochSec: now, registry: registry, pairingWindowOpen: { false })
        guard case let .accepted(p, _) = verdict else { return XCTFail("\(verdict)") }
        XCTAssertEqual(p.nodeId, pin.nodeId)
        let absent: (Pin) -> StatusLookup = { _ in .absent }
        guard case .accepted = PeerChainVerifier.verify(chain: [c.leaf, c.node], mode: .expectPairing(pin), nowEpochSec: now, registry: absent, pairingWindowOpen: { false }) else { return XCTFail() }
    }

    func testTheVerifierRefusesAWrongPinAnExpiredLeafAndABadSignature() throws {
        let c = try chain()
        let pin = c.nik.pin
        let paired: (Pin) -> StatusLookup = { _ in .known(.paired) }
        func code(_ v: ChainVerdict) -> String { if case let .rejected(c, _) = v { return c.rawValue } else { return "accepted" } }
        XCTAssertEqual(code(PeerChainVerifier.verify(chain: [c.leaf, c.node], mode: .expectPaired(testPin(1)), nowEpochSec: now, registry: paired, pairingWindowOpen: { false })), "PIN_MISMATCH")
        XCTAssertEqual(code(PeerChainVerifier.verify(chain: [c.leaf, c.node], mode: .expectPaired(pin), nowEpochSec: now + 15 * 24 * 3600 + 3 * 3600, registry: paired, pairingWindowOpen: { false })), "CLOCK_SKEW")
        var broken = c.leaf
        broken[broken.count - 3] ^= 0x55
        XCTAssertEqual(code(PeerChainVerifier.verify(chain: [broken, c.node], mode: .expectPaired(pin), nowEpochSec: now, registry: paired, pairingWindowOpen: { false })), "BAD_SIGNATURE")
        XCTAssertEqual(code(PeerChainVerifier.verify(chain: [c.leaf], mode: .expectPaired(pin), nowEpochSec: now, registry: paired, pairingWindowOpen: { false })), "CHAIN_LENGTH")
        XCTAssertEqual(code(PeerChainVerifier.verify(chain: [c.node, c.leaf], mode: .expectPaired(pin), nowEpochSec: now, registry: paired, pairingWindowOpen: { false })), "EXTENSION_MISSING")
    }

    func testARevokedOrUnknownPinIsRefusedWhateverTheChainSays() throws {
        let c = try chain()
        let pin = c.nik.pin
        func code(_ s: StatusLookup, mode: ChainMode) -> String {
            if case let .rejected(c, _) = PeerChainVerifier.verify(chain: [c.leaf, c.node], mode: mode, nowEpochSec: now, registry: { _ in s }, pairingWindowOpen: { true }) { return c.rawValue }
            return "accepted"
        }
        XCTAssertEqual(code(.known(.revoked), mode: .expectPaired(pin)), "PIN_REVOKED")
        XCTAssertEqual(code(.known(.suspended), mode: .expectPaired(pin)), "PIN_SUSPENDED")
        XCTAssertEqual(code(.absent, mode: .expectPaired(pin)), "PIN_UNKNOWN")
        XCTAssertEqual(code(.unreadable, mode: .expectPaired(pin)), "REGISTRY_UNREADABLE")
        XCTAssertEqual(code(.corrupt(9), mode: .expectPaired(pin)), "REGISTRY_UNREADABLE")
        XCTAssertEqual(code(.known(.paired), mode: .expectPairing(pin)), "PIN_EXISTS")
    }

    /// An independent parse: swift-certificates reads what this lane issues, and its own signature check agrees.
    func testSwiftCertificatesParsesAndVerifiesTheIssuedCertificates() throws {
        let c = try chain()
        let node = try Certificate(derEncoded: c.node)
        let leaf = try Certificate(derEncoded: c.leaf)
        XCTAssertEqual(leaf.issuer, node.subject)
        XCTAssertEqual(node.issuer, node.subject)
        XCTAssertTrue(node.publicKey.isValidSignature(leaf.signature, for: leaf))
        XCTAssertTrue(node.publicKey.isValidSignature(node.signature, for: node))
        XCTAssertEqual(leaf.notValidAfter.timeIntervalSince(leaf.notValidBefore), Double(CertTemplates.leafLifetimeSec + CertTemplates.backdateSec), accuracy: 1)
        XCTAssertEqual(String(describing: node.subject).contains("asom-node"), true)
        let bc = try node.extensions.basicConstraints
        XCTAssertEqual(bc, .isCertificateAuthority(maxPathLength: 0))
        XCTAssertEqual(try leaf.extensions.basicConstraints, .notCertificateAuthority)
    }

    func testTheTestOnlyKeysAreRefusedByAProductionVerifier() throws {
        // key1 of lab/conformance/keys/TEST-ONLY-keys.json: its published nodeId must never become a production pin
        XCTAssertTrue(Pin.testOnlyNodeIds.contains("vaw93hb8yBZTX2LebYgzri1pfOnBlRIILoBLiyK_eN4"))
        let spki = Base64Strict.decodeEither("MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE4qjYZv8IPpVldevJ/GAe+oYlG/YpAPoqkmMxjeyqofErSay/5ls13fJbnWLTZ7Oj51JprjQj628DEDqwZM1yTw==")!
        guard case let .reject(c) = Pin.fromSpki(spki, productionKeys: true) else { return XCTFail() }
        XCTAssertEqual(c, .testOnlyKey)
    }

    // MARK: T15

    func testPeerNamesAreNormalisedStrippedAndLabelled() {
        XCTAssertEqual(PeerText.displayName("Caf\u{0065}\u{0301}"), "Caf\u{00E9} (self-reported)")
        XCTAssertEqual(PeerText.displayName("a\u{202E}b\u{0007}c\u{2066}d"), "abcd (self-reported)")
        XCTAssertEqual(PeerText.displayName(String(repeating: "x", count: 80)), String(repeating: "x", count: 32) + " (self-reported)")
    }

    func testServedModelMustByteEqualTheOfferedId() {
        XCTAssertTrue(PeerText.servedModelMatches(offered: "qwen3-8b", claimed: "qwen3-8b"))
        XCTAssertFalse(PeerText.servedModelMatches(offered: "qwen3-8b", claimed: "Qwen3-8b"))
        XCTAssertFalse(PeerText.servedModelMatches(offered: "qwen3-8b", claimed: "qwen3-8b "))
        XCTAssertFalse(PeerText.servedModelMatches(offered: "qwen3-8b", claimed: "qwen3\u{2011}8b"))
    }

    func testUsageIsClamped() {
        XCTAssertEqual(PeerText.clampUsage(10, maxTokens: 100).value, 10)
        XCTAssertEqual(PeerText.clampUsage(1000, maxTokens: 100).value, 100)
        XCTAssertTrue(PeerText.clampUsage(1000, maxTokens: 100).exceeded)
        XCTAssertEqual(PeerText.clampUsage(-5, maxTokens: 100).value, 0)
    }

    // MARK: T16

    private func norm(_ json: String, supports: Set<String> = []) -> BodyNormaliserResult {
        PeerBodyNormaliser.normalise(body: Array(json.utf8), offeredModel: "qwen3-8b", peerSupports: supports)
    }

    func testTheNormaliserKeepsTheAllowListAndRecordsDroppedNames() {
        let body = #"{"model":"gpt-4o","messages":[{"role":"user","content":"hi \"there\""}],"stream":true,"temperature":0.7,"user":"u-42","metadata":{"a":1},"safety_identifier":"s","prompt_cache_key":"k","store":true,"x_private":1,"seed":7}"#
        guard case let .ok(out, dropped) = norm(body) else { return XCTFail() }
        XCTAssertEqual(dropped, ["user", "metadata", "safety_identifier", "prompt_cache_key", "store", "x_private"])
        let text = String(decoding: out, as: UTF8.self)
        XCTAssertEqual(text, #"{"model":"qwen3-8b","messages":[{"role":"user","content":"hi \"there\""}],"stream":true,"temperature":0.7,"seed":7}"#)
    }

    func testNumbersPassThroughByteForByte() {
        guard case let .ok(out, _) = norm(#"{"temperature":0.70,"top_p":1e-1,"max_tokens":0016}"#) else { return XCTFail() }
        XCTAssertEqual(String(decoding: out, as: UTF8.self), #"{"model":"qwen3-8b","temperature":0.70,"top_p":1e-1,"max_tokens":0016}"#)
    }

    func testCapabilityGatedFieldsMakeThePeerAnIneligibleCandidate() {
        XCTAssertEqual(norm(#"{"tools":[]}"#), .peerNotACandidate(missing: ["tools"]))
        guard case let .ok(out, dropped) = norm(#"{"tools":[],"response_format":{"type":"json_object"}}"#, supports: ["tools", "response_format"]) else { return XCTFail() }
        XCTAssertTrue(dropped.isEmpty)
        XCTAssertTrue(String(decoding: out, as: UTF8.self).contains("\"tools\":[]"))
    }

    func testMalformedBodiesAndDuplicateMembersAreRefused() {
        for bad in ["", "[]", "{", #"{"a":}"#, #"{"a":1,"a":2}"#, #"{"a":1} x"#, "null", #"{"model":"a" "b":1}"#] {
            guard case .malformed = norm(bad) else { return XCTFail("accepted \(bad)") }
        }
    }

    func testTheModelIsRewrittenToTheOfferedConcreteId() {
        guard case let .ok(out, _) = norm(#"{"model":"auto","messages":[]}"#) else { return XCTFail() }
        XCTAssertTrue(String(decoding: out, as: UTF8.self).hasPrefix(#"{"model":"qwen3-8b""#))
    }

    // MARK: registry file store

    func testTheFileStoreSurvivesARestartAndIsOwnerOnly() throws {
        let dir = NSTemporaryDirectory() + "asom-reg-\(getpid())-\(UInt32.random(in: 0...UInt32.max))"
        try FileManager.default.createDirectory(atPath: dir, withIntermediateDirectories: true)
        addTeardownBlock { try? FileManager.default.removeItem(atPath: dir) }
        let path = dir + "/peers.json"
        let reg = PeerRegistry(FileRegistryStore(path: path))
        let c = PairingCeremony(pin: testPin(5), label: "Dell tower", platform: "linux", clazz: .own, transcript: [UInt8](repeating: 3, count: 32), grantedInbound: [])
        c.localApprove(); c.remoteApprove()
        XCTAssertEqual(reg.commitPairing(c, nowMs: 5), .changed(StatusChange(pin: testPin(5), from: nil, to: .paired, goaway: nil)))
        _ = reg.setRoute(testPin(5), enabled: true, ceiling: .d1)
        var st = stat()
        XCTAssertEqual(lstat(path, &st), 0)
        XCTAssertEqual(st.st_mode & 0o777, 0o600)
        let again = PeerRegistry(FileRegistryStore(path: path))
        XCTAssertEqual(again.statusLookup(testPin(5)), .known(.paired))
        XCTAssertEqual(again.authorizeOutbound(testPin(5)), .allow(.d1))
        _ = again.revoke(testPin(5), nowMs: 9)
        XCTAssertEqual(PeerRegistry(FileRegistryStore(path: path)).statusLookup(testPin(5)), .known(.revoked))
    }

    func testACorruptFileMeansUnreadableNeverEmpty() throws {
        let path = NSTemporaryDirectory() + "asom-reg-corrupt-\(getpid())-\(UInt32.random(in: 0...UInt32.max))"
        try "not json".write(toFile: path, atomically: false, encoding: .utf8)
        addTeardownBlock { try? FileManager.default.removeItem(atPath: path) }
        let reg = PeerRegistry(FileRegistryStore(path: path))
        XCTAssertEqual(reg.statusLookup(testPin(5)), .unreadable)
        XCTAssertEqual(reg.authorizeOutbound(testPin(5)), .deny(.unreadable))
        let c = PairingCeremony(pin: testPin(5), label: "x", platform: "linux", clazz: .own, transcript: [UInt8](repeating: 3, count: 32), grantedInbound: [])
        c.localApprove(); c.remoteApprove()
        XCTAssertEqual(reg.commitPairing(c, nowMs: 1), .refused(.storeUnreadable), "a corrupt registry is never silently replaced")
    }

    func testASymlinkedRegistryIsRefused() throws {
        let dir = NSTemporaryDirectory() + "asom-reg-link-\(getpid())-\(UInt32.random(in: 0...UInt32.max))"
        try FileManager.default.createDirectory(atPath: dir, withIntermediateDirectories: true)
        addTeardownBlock { try? FileManager.default.removeItem(atPath: dir) }
        FileManager.default.createFile(atPath: dir + "/real.json", contents: Data("{}".utf8))
        XCTAssertEqual(symlink(dir + "/real.json", dir + "/peers.json"), 0)
        XCTAssertEqual(PeerRegistry(FileRegistryStore(path: dir + "/peers.json")).statusLookup(testPin(1)), .unreadable)
    }
}
