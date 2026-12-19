// `verifyPeerChain` (trust.md 3.2): the one function both ends of every connection use, and the ONLY trust path of this lane.
// SecTrust is NEVER the verifier: the transport's verify block hands the presented chain to this function and nothing else decides.
// It returns a typed verdict, never a boolean, and it does not throw on any input: a certificate that cannot be read, a registry that cannot be read and
// an unexpected condition are all refusals. The chain is exactly [leaf, node] as DER. The TLS stack checks CertificateVerify against the leaf key; this
// function ties the leaf to the node key and the node key to a pin and to the registry.
//
// Parsing: swift-asn1's DER parser plus the strict template profile of trust.md 2.4 (CertParse below). X509.Certificate (swift-certificates) is used by
// the tests as an independent parse of the certificates this lane issues; it is not the verifier (see docs/s3/APPLE_MESH.md, deviation DV-1).
#if canImport(CryptoKit)
import CryptoKit
#else
import Crypto
#endif

public enum ChainMode: Sendable {
    case expectPaired(Pin)
    case expectPairing(Pin)
    case establishedServer
    case pairingServer

    public var name: String {
        switch self {
        case .expectPaired: return "expectPaired"
        case .expectPairing: return "expectPairing"
        case .establishedServer: return "established"
        case .pairingServer: return "pairingServer"
        }
    }
}

/// Every refusal of the verifier. All of them reach the peer as the same TLS alert; the code is for the local ledger and the vectors.
public enum ChainReject: String, Sendable, CaseIterable {
    case chainLength = "CHAIN_LENGTH", certMalformed = "CERT_MALFORMED", keyUnsupported = "KEY_UNSUPPORTED", sigAlgUnsupported = "SIG_ALG_UNSUPPORTED"
    case unknownCriticalExtension = "UNKNOWN_CRITICAL_EXTENSION", extensionMissing = "EXTENSION_MISSING", extensionInvalid = "EXTENSION_INVALID"
    case nodeNotCa = "NODE_NOT_CA", pathlenViolation = "PATHLEN_VIOLATION", leafIsCa = "LEAF_IS_CA", leafKeyUsage = "LEAF_KEY_USAGE", leafEku = "LEAF_EKU"
    case issuerMismatch = "ISSUER_MISMATCH", akiMismatch = "AKI_MISMATCH", badSignature = "BAD_SIGNATURE", leafLifetime = "LEAF_LIFETIME", clockSkew = "CLOCK_SKEW"
    case testOnlyKey = "TEST_ONLY_KEY", pinMismatch = "PIN_MISMATCH", pinUnknown = "PIN_UNKNOWN", pinSuspended = "PIN_SUSPENDED", pinRevoked = "PIN_REVOKED"
    case pinExists = "PIN_EXISTS", pairingWindowClosed = "PAIRING_WINDOW_CLOSED", registryUnreadable = "REGISTRY_UNREADABLE", `internal` = "INTERNAL"
}

public enum ChainVerdict: Sendable {
    case accepted(pin: Pin, mode: ChainMode)
    case rejected(ChainReject, why: String)
}

struct CertExtension { let oid: String; let critical: Bool; let value: [UInt8] }

/// A certificate read with the strict reader. The shape is the one the two templates produce: version 3, no unique ids, one extensions block.
struct ParsedCert {
    let tbs: [UInt8]
    let signatureAlgorithm: [UInt8]
    let tbsSignatureAlgorithm: [UInt8]
    let signatureBits: [UInt8]
    let issuerDer: [UInt8]
    let subjectDer: [UInt8]
    let notBefore: Int64
    let notAfter: Int64
    let spki: [UInt8]
    let extensions: [CertExtension]
    let duplicateExtension: String?

    func ext(_ oid: String) -> CertExtension? { extensions.first { $0.oid == oid } }

    static func parse(_ der: [UInt8]) throws -> ParsedCert {
        let cert = try DerReader.expect(try DerReader.single(der), Der.sequence, "Certificate")
        let top = try DerReader.children(cert)
        if top.count != 3 { throw DerError("Certificate has \(top.count) elements") }
        let tbsEl = try DerReader.expect(top[0], Der.sequence, "TBSCertificate")
        let outerAlg = try DerReader.expect(top[1], Der.sequence, "signatureAlgorithm")
        let sigEl = try DerReader.expect(top[2], Der.bitString, "signatureValue")
        let sig = sigEl.content
        if sig.isEmpty || sig[0] != 0 { throw DerError("signature BIT STRING has unused bits") }

        let f = try DerReader.children(tbsEl)
        var i = 0
        func next(_ what: String) throws -> Tlv {
            guard i < f.count else { throw DerError("TBSCertificate is missing \(what)") }
            i += 1
            return f[i - 1]
        }
        let ver = try DerReader.expect(try next("version"), 0xA0, "version")
        let verInner = try DerReader.children(ver)
        if verInner.count != 1 { throw DerError("not an X.509 v3 certificate") }
        if try DerReader.smallInteger(verInner[0]) != 2 { throw DerError("not an X.509 v3 certificate") }
        let serial = try DerReader.expect(try next("serialNumber"), Der.integer, "serialNumber")
        let sc = serial.content
        if sc.isEmpty || sc.count > 21 || sc[0] & 0x80 != 0 { throw DerError("serialNumber") }
        if sc.count > 1 && sc[0] == 0 && sc[1] & 0x80 == 0 { throw DerError("serialNumber is not minimal") }
        let innerAlg = try DerReader.expect(try next("signature"), Der.sequence, "TBS signature algorithm")
        let issuer = try DerReader.expect(try next("issuer"), Der.sequence, "issuer")
        let validity = try DerReader.children(try DerReader.expect(try next("validity"), Der.sequence, "validity"))
        if validity.count != 2 { throw DerError("validity has \(validity.count) elements") }
        let notBefore = try DerReader.time(validity[0])
        let notAfter = try DerReader.time(validity[1])
        let subject = try DerReader.expect(try next("subject"), Der.sequence, "subject")
        let spki = try DerReader.expect(try next("subjectPublicKeyInfo"), Der.sequence, "subjectPublicKeyInfo")
        let extWrap = try DerReader.expect(try next("extensions"), 0xA3, "extensions")
        if i != f.count { throw DerError("unexpected element after the extensions") }
        let extSeqs = try DerReader.children(extWrap)
        if extSeqs.count != 1 { throw DerError("extensions wrapper") }
        var exts: [CertExtension] = []
        var dup: String?
        for e in try DerReader.children(try DerReader.expect(extSeqs[0], Der.sequence, "Extensions")) {
            let parts = try DerReader.children(try DerReader.expect(e, Der.sequence, "Extension"))
            if parts.count < 2 || parts.count > 3 { throw DerError("Extension has \(parts.count) elements") }
            let oid = try DerReader.oidString(parts[0])
            var critical = false
            if parts.count == 3 {
                if !(try DerReader.boolean(parts[1])) { throw DerError("explicit DEFAULT FALSE criticality") }
                critical = true
            }
            let value = try DerReader.expect(parts[parts.count - 1], Der.octetString, "extnValue").content
            if exts.contains(where: { $0.oid == oid }) { dup = oid }
            exts.append(CertExtension(oid: oid, critical: critical, value: value))
        }
        if exts.isEmpty { throw DerError("empty Extensions") }
        return ParsedCert(tbs: tbsEl.whole, signatureAlgorithm: outerAlg.whole, tbsSignatureAlgorithm: innerAlg.whole, signatureBits: Array(sig.dropFirst()),
                          issuerDer: issuer.whole, subjectDer: subject.whole, notBefore: notBefore, notAfter: notAfter, spki: spki.whole, extensions: exts, duplicateExtension: dup)
    }
}

struct BasicConstraints {
    let ca: Bool
    let pathLen: Int64?
    static func parse(_ value: [UInt8]) throws -> BasicConstraints {
        let seq = try DerReader.expect(try DerReader.single(value), Der.sequence, "BasicConstraints")
        let c = try DerReader.children(seq)
        var i = 0
        var ca = false
        if i < c.count, c[i].tag == Der.boolean {
            if !(try DerReader.boolean(c[i])) { throw DerError("explicit DEFAULT FALSE cA") }
            ca = true
            i += 1
        }
        var path: Int64?
        if i < c.count, c[i].tag == Der.integer {
            path = try DerReader.smallInteger(c[i])
            i += 1
        }
        if i != c.count { throw DerError("BasicConstraints has extra elements") }
        return BasicConstraints(ca: ca, pathLen: path)
    }
}

enum KeyUsageParser {
    /// The set of set bit positions; the named-bit-list DER form (no trailing zero bits) only.
    static func parse(_ value: [UInt8]) throws -> Set<Int> {
        let bs = try DerReader.expect(try DerReader.single(value), Der.bitString, "KeyUsage")
        let c = bs.content
        if c.count < 2 { throw DerError("KeyUsage is empty") }
        let unused = Int(c[0])
        if unused > 7 { throw DerError("KeyUsage unused bits") }
        let data = Array(c.dropFirst())
        if data.count > 2 { throw DerError("KeyUsage is longer than 9 bits") }
        let last = Int(data[data.count - 1])
        if last == 0 { throw DerError("KeyUsage has a trailing zero byte") }
        if last & ((1 << unused) - 1) != 0 { throw DerError("KeyUsage unused bits are not zero") }
        if unused != last.trailingZeroBitCount { throw DerError("KeyUsage is not a minimal named bit list") }
        var bits = Set<Int>()
        for k in 0..<(data.count * 8 - unused) where Int(data[k / 8]) & (0x80 >> (k % 8)) != 0 { bits.insert(k) }
        return bits
    }
}

enum ExtKeyUsageParser {
    static func parse(_ value: [UInt8]) throws -> [String] {
        let seq = try DerReader.expect(try DerReader.single(value), Der.sequence, "ExtKeyUsage")
        let c = try DerReader.children(seq)
        if c.isEmpty { throw DerError("empty ExtKeyUsage") }
        return try c.map { try DerReader.oidString($0) }
    }
}

enum KeyIdParsers {
    static func subjectKeyId(_ value: [UInt8]) throws -> [UInt8] {
        let o = try DerReader.expect(try DerReader.single(value), Der.octetString, "SubjectKeyIdentifier")
        if o.content.isEmpty { throw DerError("empty SubjectKeyIdentifier") }
        return o.content
    }

    /// `AuthorityKeyIdentifier ::= SEQUENCE { keyIdentifier [0] IMPLICIT OCTET STRING }`, with nothing else in it.
    static func authorityKeyId(_ value: [UInt8]) throws -> [UInt8] {
        let seq = try DerReader.expect(try DerReader.single(value), Der.sequence, "AuthorityKeyIdentifier")
        let c = try DerReader.children(seq)
        if c.count != 1 { throw DerError("AuthorityKeyIdentifier must hold only keyIdentifier") }
        _ = try DerReader.expect(c[0], 0x80, "keyIdentifier")
        if c[0].content.isEmpty { throw DerError("empty keyIdentifier") }
        return c[0].content
    }
}

/// ES256 over P-256: a DER ECDSA-Sig-Value to the raw 64-byte r||s (strict, minimal), the order check, and the verification.
public enum Es256 {
    /// Verifies a raw 64-byte r||s over `message` under a strict 91-byte SPKI (low-S and high-S both verify).
    public static func verify(spki: [UInt8], message: [UInt8], raw: [UInt8]) -> Bool {
        guard let k = SpkiP256.strict(spki), rangeOk(raw) else { return false }
        return verify(k, message, raw)
    }

    private static let order: [UInt8] = Hashes.unhex("ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551")!

    public static func derToRaw(_ der: [UInt8]) -> [UInt8]? {
        guard let seq = try? DerReader.expect(try DerReader.single(der), Der.sequence, "sig"), let c = try? DerReader.children(seq), c.count == 2 else { return nil }
        var out: [UInt8] = []
        for el in c {
            guard el.tag == Der.integer, var v = Optional(el.content), !v.isEmpty, v[0] & 0x80 == 0 else { return nil }
            if v.count > 1 && v[0] == 0 && v[1] & 0x80 == 0 { return nil }
            if v[0] == 0 && v.count > 1 { v.removeFirst() }
            if v.count > 32 { return nil }
            out += [UInt8](repeating: 0, count: 32 - v.count) + v
        }
        return out
    }

    private static func lessThanOrder(_ x: ArraySlice<UInt8>) -> Bool {
        for (a, b) in zip(x, order) where a != b { return a < b }
        return false
    }

    /// r and s in [1, n-1].
    public static func rangeOk(_ raw: [UInt8]) -> Bool {
        guard raw.count == 64 else { return false }
        for half in [raw[0..<32], raw[32..<64]] where half.allSatisfy({ $0 == 0 }) || !lessThanOrder(half) { return false }
        return true
    }

    static func verify(_ key: P256.Signing.PublicKey, _ message: [UInt8], _ raw: [UInt8]) -> Bool {
        guard let sig = try? P256.Signing.ECDSASignature(rawRepresentation: raw) else { return false }
        return key.isValidSignature(sig, for: message)
    }
}

public enum PeerChainVerifier {
    public static let alert = "certificate_unknown"
    public static let skewSec: Int64 = 2 * 3600
    /// trust.md 3.2 as amended by R4-T-06: a leaf is minted for 14 days from one hour in the past, so notAfter - notBefore is at most 14 days + 1 hour.
    public static let leafMaxLifetimeSec: Int64 = CertTemplates.leafLifetimeSec + CertTemplates.backdateSec

    public static func verify(chain: [[UInt8]], mode: ChainMode, nowEpochSec: Int64, registry: (Pin) -> StatusLookup, pairingWindowOpen: () -> Bool,
                              productionKeys: Bool = true) -> ChainVerdict {
        switch analyse(chain, nowEpochSec, productionKeys) {
        case let .bad(v): return v
        case let .good(pin): return applyMode(pin, mode, lookup(registry, pin), pairingWindowOpen)
        }
    }

    /// The server side (kept for the vectors and for a future lender role; this lane never listens): ESTABLISHED_SERVER, unless the pin is unknown and
    /// a pairing window is open, in which case PAIRING_SERVER.
    public static func verifyServer(chain: [[UInt8]], nowEpochSec: Int64, registry: (Pin) -> StatusLookup, pairingWindowOpen: () -> Bool, productionKeys: Bool = true) -> ChainVerdict {
        switch analyse(chain, nowEpochSec, productionKeys) {
        case let .bad(v): return v
        case let .good(pin):
            let status = lookup(registry, pin)
            let mode: ChainMode = (status == .absent && windowOpen(pairingWindowOpen)) ? .pairingServer : .establishedServer
            return applyMode(pin, mode, status, pairingWindowOpen)
        }
    }

    private static func rej(_ c: ChainReject, _ why: String) -> ChainVerdict { .rejected(c, why: why) }
    private static func lookup(_ r: (Pin) -> StatusLookup, _ p: Pin) -> StatusLookup { r(p) }
    private static func windowOpen(_ probe: () -> Bool) -> Bool { probe() }

    private static func applyMode(_ pin: Pin, _ mode: ChainMode, _ status: StatusLookup, _ pairingWindowOpen: () -> Bool) -> ChainVerdict {
        switch mode {
        case let .expectPaired(p): if !pin.equalsConstantTime(p) { return rej(.pinMismatch, "the node key is not the expected pin") }
        case let .expectPairing(p): if !pin.equalsConstantTime(p) { return rej(.pinMismatch, "the node key is not the pin from the QR") }
        case .establishedServer, .pairingServer: break
        }
        if case .pairingServer = mode, !windowOpen(pairingWindowOpen) { return rej(.pairingWindowClosed, "no pairing window is open") }
        var needsPaired = false, pairing = false
        switch mode {
        case .expectPaired, .establishedServer: needsPaired = true
        case .expectPairing, .pairingServer: pairing = true
        }
        switch status {
        case .unreadable: return rej(.registryUnreadable, "the registry could not be read")
        case .corrupt: return rej(.registryUnreadable, "the registry holds a status this code does not know")
        case .absent: if needsPaired { return rej(.pinUnknown, "no registry row for this pin") }
        case let .known(s):
            switch s {
            case .paired: if pairing { return rej(.pinExists, "the pin already has a registry row; pairing admits only an absent one") }
            case .suspended: if needsPaired || pairing { return rej(.pinSuspended, "the peer is suspended") }
            case .revoked: return rej(.pinRevoked, "the peer is revoked")
            }
        }
        return .accepted(pin: pin, mode: mode)
    }

    private enum Analysis {
        case good(Pin)
        case bad(ChainVerdict)
    }

    private static func bad(_ c: ChainReject, _ why: String) -> Analysis { .bad(rej(c, why)) }

    private static let known: Set<String> = [Oids.basicConstraints, Oids.keyUsage, Oids.extKeyUsage, Oids.subjectKeyId, Oids.authorityKeyId]

    private static func analyse(_ chain: [[UInt8]], _ now: Int64, _ productionKeys: Bool) -> Analysis {
        if chain.count != 2 { return bad(.chainLength, "the chain has \(chain.count) certificates; exactly [leaf, node] is required") }
        let leaf: ParsedCert, node: ParsedCert
        do {
            leaf = try ParsedCert.parse(chain[0])
            node = try ParsedCert.parse(chain[1])
        } catch { return bad(.certMalformed, "a certificate is not well-formed DER of the template shape") }

        guard let nodeKey = SpkiP256.strict(node.spki), SpkiP256.strict(leaf.spki) != nil else { return bad(.keyUnsupported, "a key is not an uncompressed P-256 public key") }

        for c in [node, leaf] where c.signatureAlgorithm != CertTemplates.ecdsaSha256AlgId || c.tbsSignatureAlgorithm != CertTemplates.ecdsaSha256AlgId {
            return bad(.sigAlgUnsupported, "a certificate is not signed with ecdsa-with-SHA256")
        }
        for c in [node, leaf] {
            if c.duplicateExtension != nil { return bad(.extensionInvalid, "an extension appears twice") }
            if c.extensions.contains(where: { $0.critical && !known.contains($0.oid) }) { return bad(.unknownCriticalExtension, "a critical extension is not understood") }
        }
        guard let nodeBc = node.ext(Oids.basicConstraints) else { return bad(.extensionMissing, "the node certificate has no basicConstraints") }
        guard let nodeKu = node.ext(Oids.keyUsage) else { return bad(.extensionMissing, "the node certificate has no keyUsage") }
        guard let nodeSki = node.ext(Oids.subjectKeyId) else { return bad(.extensionMissing, "the node certificate has no subjectKeyIdentifier") }
        guard let leafBc = leaf.ext(Oids.basicConstraints) else { return bad(.extensionMissing, "the leaf has no basicConstraints") }
        guard let leafKu = leaf.ext(Oids.keyUsage) else { return bad(.extensionMissing, "the leaf has no keyUsage") }
        guard let leafEku = leaf.ext(Oids.extKeyUsage) else { return bad(.extensionMissing, "the leaf has no extKeyUsage") }
        guard let leafAki = leaf.ext(Oids.authorityKeyId) else { return bad(.extensionMissing, "the leaf has no authorityKeyIdentifier") }
        if !nodeBc.critical || !nodeKu.critical || !leafBc.critical || !leafKu.critical { return bad(.extensionInvalid, "basicConstraints and keyUsage must be critical") }

        let nBc: BasicConstraints, lBc: BasicConstraints
        let nKu: Set<Int>, lKu: Set<Int>
        let nSki: [UInt8], lAki: [UInt8]
        let lEku: [String]
        do {
            nBc = try BasicConstraints.parse(nodeBc.value)
            nKu = try KeyUsageParser.parse(nodeKu.value)
            nSki = try KeyIdParsers.subjectKeyId(nodeSki.value)
            lBc = try BasicConstraints.parse(leafBc.value)
            lKu = try KeyUsageParser.parse(leafKu.value)
            lEku = try ExtKeyUsageParser.parse(leafEku.value)
            lAki = try KeyIdParsers.authorityKeyId(leafAki.value)
        } catch { return bad(.extensionInvalid, "an extension value is not well-formed") }

        if !nBc.ca || nKu != [KeyUsageBits.keyCertSign] { return bad(.nodeNotCa, "the node certificate is not a CA with exactly keyCertSign") }
        if nBc.pathLen != 0 { return bad(.pathlenViolation, "the node certificate must carry pathLen 0") }
        if lBc.ca || lKu.contains(KeyUsageBits.keyCertSign) { return bad(.leafIsCa, "the leaf is a CA or may sign certificates") }
        if lBc.pathLen != nil { return bad(.extensionInvalid, "a non-CA leaf carries a path length") }
        if !lKu.contains(KeyUsageBits.digitalSignature) { return bad(.leafKeyUsage, "the leaf keyUsage lacks digitalSignature") }
        if !lEku.contains(Oids.serverAuth) || !lEku.contains(Oids.clientAuth) { return bad(.leafEku, "the leaf must allow both serverAuth and clientAuth") }

        if leaf.issuerDer != node.subjectDer || node.issuerDer != node.subjectDer { return bad(.issuerMismatch, "the leaf issuer is not the node subject, or the node is not self-issued") }
        if !Hashes.constantTimeEquals(lAki, nSki) { return bad(.akiMismatch, "the leaf authorityKeyIdentifier is not the node subjectKeyIdentifier") }

        if !signatureOk(node, nodeKey) || !signatureOk(leaf, nodeKey) { return bad(.badSignature, "a certificate signature does not verify under the node key") }

        let lifetime = leaf.notAfter - leaf.notBefore
        if lifetime < 0 || lifetime > leafMaxLifetimeSec { return bad(.leafLifetime, "the leaf validity is longer than 14 days + 1 hour, or runs backwards") }
        if now < leaf.notBefore - skewSec { return bad(.clockSkew, "the leaf is not yet valid") }
        if now > leaf.notAfter + skewSec { return bad(.clockSkew, "the leaf has expired") }

        switch Pin.fromSpki(node.spki, productionKeys: productionKeys) {
        case let .ok(pin): return .good(pin)
        case let .reject(code): return bad(code == .testOnlyKey ? .testOnlyKey : .keyUnsupported, "the node key cannot be a pin")
        }
    }

    private static func signatureOk(_ c: ParsedCert, _ key: P256.Signing.PublicKey) -> Bool {
        guard let raw = Es256.derToRaw(c.signatureBits), Es256.rangeOk(raw) else { return false }
        return Es256.verify(key, c.tbs, raw)
    }
}
