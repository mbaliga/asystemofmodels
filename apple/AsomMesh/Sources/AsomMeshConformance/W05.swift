// W05: fingerprints, strict pins, the two certificate templates and verifyPeerChain (trust.md 2.3, 2.4, 3.2, 15; LAB_SPEC 7.4). Every kind runs.
import AsomMeshCore
import Foundation

public struct W05: Family {
    public init() {}
    public let name = "W05"
    public let files = ["wire/W05-fingerprints.json"]

    public func observe(_ v: Vector) throws -> Observed {
        let i = v.input
        switch v.kind {
        case "pinDerive":
            let spki = try i.hex("spkiHex")
            guard case let .ok(pin) = Pin.fromSpki(spki, productionKeys: false) else { throw LawViolation("a strict SPKI was not imported") }
            if pin.bytes() != Hashes.sha256(spki) { throw LawViolation("pin differs from SHA-256 of the SPKI") }
            return .ok(jo([("pinHex", js(Hashes.hex(pin.bytes()))), ("nodeId", js(pin.nodeId)), ("nodeTag", js(pin.nodeTag)), ("display", js(pin.display))]))
        case "pinTag":
            guard let pin = Pin.ofHash(try i.hex("pinHex")) else { throw LawViolation("pin is not 32 bytes") }
            guard Pin.fromNodeId(pin.nodeId)?.equalsConstantTime(pin) == true else { throw LawViolation("nodeId does not decode back to the pin") }
            return .ok(jo([("nodeId", js(pin.nodeId)), ("nodeTag", js(pin.nodeTag)), ("display", js(pin.display))]))
        case "spkiImport":
            switch Pin.fromSpki(try i.hex("spkiHex"), productionKeys: try i.bool("productionKeys")) {
            case let .ok(p): return .ok(jo([("pinHex", js(Hashes.hex(p.bytes())))]))
            case let .reject(c): return .reject(c.rawValue)
            }
        case "pinCompare":
            let a = try i.hex("aHex"), b = try i.hex("bHex")
            let eq = a.count == Pin.length && b.count == Pin.length && Hashes.constantTimeEquals(a, b)
            return .ok(jo([("equal", .bool(eq))]))
        case "template": return try template(i)
        case "chain": return try chain(i)
        default: throw LawViolation("unknown W05 kind \(v.kind)")
        }
    }

    private static func keySpki(_ name: String) throws -> [UInt8] {
        let path = VectorLoader.conformanceDir() + "/keys/TEST-ONLY-keys.json"
        guard let data = FileManager.default.contents(atPath: path), case let .success(doc) = StrictJSON.parse([UInt8](data)),
              let b64 = doc.member(name)?.member("spki_b64")?.stringValue, let spki = Base64Strict.decodeEither(b64) else { throw LawViolation("TEST-ONLY key \(name)") }
        return spki
    }

    private func template(_ i: JValue) throws -> Observed {
        let nik = try W05.keySpki(try i.str("nikKey"))
        let serial = try i.hex("serialHex")
        let t = try i.int("epochSec")
        let sig = try i.hex("sigRawHex")
        let tbs: [UInt8]
        if try i.str("role") == "node" {
            tbs = CertTemplates.nodeTbs(nikSpki: nik, serial: serial, createdEpochSec: t)
        } else {
            tbs = CertTemplates.leafTbs(nikSpki: nik, leafSpki: try W05.keySpki(try i.str("leafKey")), serial: serial, nowEpochSec: t)
        }
        guard let cert = CertTemplates.assemble(tbs: tbs, signatureRaw: sig) else { throw LawViolation("signature is not 64 bytes") }
        if !Es256.verify(spki: nik, message: tbs, raw: sig) { throw LawViolation("the golden signature does not verify under the node key") }
        return .ok(jo([("tbsHex", js(Hashes.hex(tbs))), ("certHex", js(Hashes.hex(cert))), ("skiHex", js(Hashes.hex(CertTemplates.subjectKeyId(nik))))]))
    }

    private func chain(_ i: JValue) throws -> Observed {
        let chain = try i.strings("chainHex").map { h -> [UInt8] in
            guard let b = Hashes.unhex(h) else { throw LawViolation("bad chain hex") }
            return b
        }
        guard let modeObj = i.member("mode") else { throw LawViolation("mode") }
        let now = try i.int("nowEpochSec")
        let def = try i.str("registryDefault")
        var table: [String: String] = [:]
        for m in i.member("registry")?.members ?? [] { table[m.name] = m.value.stringValue ?? "" }
        let window = try i.bool("windowOpen")
        let production = try i.bool("productionKeys")
        let registry: (Pin) -> StatusLookup = { pin in
            switch table[pin.nodeId] ?? def {
            case "PAIRED": return .known(.paired)
            case "SUSPENDED": return .known(.suspended)
            case "REVOKED": return .known(.revoked)
            case "CORRUPT": return .corrupt(9)
            case "ABSENT": return .absent
            default: return .unreadable
            }
        }
        func pinOf() throws -> Pin {
            guard let p = Pin.fromNodeId(try modeObj.str("pin")) else { throw LawViolation("mode.pin is not a nodeId") }
            return p
        }
        let verdict: ChainVerdict
        switch try modeObj.str("kind") {
        case "expectPaired": verdict = PeerChainVerifier.verify(chain: chain, mode: .expectPaired(try pinOf()), nowEpochSec: now, registry: registry, pairingWindowOpen: { window }, productionKeys: production)
        case "expectPairing": verdict = PeerChainVerifier.verify(chain: chain, mode: .expectPairing(try pinOf()), nowEpochSec: now, registry: registry, pairingWindowOpen: { window }, productionKeys: production)
        case "established": verdict = PeerChainVerifier.verify(chain: chain, mode: .establishedServer, nowEpochSec: now, registry: registry, pairingWindowOpen: { window }, productionKeys: production)
        case "pairingServer": verdict = PeerChainVerifier.verify(chain: chain, mode: .pairingServer, nowEpochSec: now, registry: registry, pairingWindowOpen: { window }, productionKeys: production)
        case "server": verdict = PeerChainVerifier.verifyServer(chain: chain, nowEpochSec: now, registry: registry, pairingWindowOpen: { window }, productionKeys: production)
        default: throw LawViolation("unknown mode")
        }
        switch verdict {
        case let .accepted(pin, mode): return .ok(jo([("pin", js(pin.nodeId)), ("mode", js(mode.name))]))
        case let .rejected(code, _): return .reject(code.rawValue)
        }
    }
}
