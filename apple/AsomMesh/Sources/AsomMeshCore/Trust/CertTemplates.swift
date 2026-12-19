// The two FIXED certificate templates of trust.md 2.4, as DER. Both are ECDSA P-256 with SHA-256 only.
//  - Node certificate: self-signed, CN=asom-node <nodeTag>, valid from creation minus one hour to 99991231235959Z, basicConstraints CA:TRUE pathLen 0
//    (critical), keyUsage keyCertSign (critical), subjectKeyIdentifier.
//  - Session leaf: issued by the node key, CN=asom-session <nodeTag>, from now minus one hour to now plus 14 days, basicConstraints CA:FALSE (critical),
//    keyUsage digitalSignature (critical), extKeyUsage serverAuth+clientAuth, authorityKeyIdentifier = the node SKI.
// The `*Tbs` functions are deterministic in their inputs. The signature is made by the NIK holder (the Secure Enclave on a device), over exactly these bytes.

public enum Oids {
    public static let ecdsaSha256 = "1.2.840.10045.4.3.2"
    public static let commonName = "2.5.4.3"
    public static let subjectKeyId = "2.5.29.14"
    public static let keyUsage = "2.5.29.15"
    public static let basicConstraints = "2.5.29.19"
    public static let authorityKeyId = "2.5.29.35"
    public static let extKeyUsage = "2.5.29.37"
    public static let serverAuth = "1.3.6.1.5.5.7.3.1"
    public static let clientAuth = "1.3.6.1.5.5.7.3.2"
}

public enum KeyUsageBits {
    public static let digitalSignature = 0
    public static let keyCertSign = 5
}

public enum CertTemplates {
    public static let nodeNotAfterEpochSec: Int64 = 253_402_300_799  // 9999-12-31T23:59:59Z
    public static let leafLifetimeSec: Int64 = 14 * 24 * 3600
    public static let backdateSec: Int64 = 3600

    public static let ecdsaSha256AlgId: [UInt8] = Der.seq(Der.oidValue(Oids.ecdsaSha256))

    /// RFC 7093 method 1 with SHA-256: the leftmost 160 bits of the hash of the 65-byte public point. No SHA-1 anywhere.
    public static func subjectKeyId(_ spki: [UInt8]) -> [UInt8] {
        precondition(SpkiP256.strict(spki) != nil, "not a strict P-256 SPKI")
        return Array(Hashes.sha256(Array(spki[26..<91])).prefix(20))
    }

    public static func nodeTag(_ spki: [UInt8]) -> String { Pin.nodeTag(of: Hashes.sha256(spki)) }

    private static func name(_ prefix: String, _ spki: [UInt8]) -> [UInt8] {
        Der.seq(Der.setOf(Der.seq(Der.oidValue(Oids.commonName), Der.utf8Value("\(prefix) \(nodeTag(spki))"))))
    }

    public static func nodeName(_ nikSpki: [UInt8]) -> [UInt8] { name("asom-node", nikSpki) }

    private static func ext(_ oid: String, critical: Bool, _ value: [UInt8]) -> [UInt8] {
        critical ? Der.seq(Der.oidValue(oid), Der.booleanValue(true), Der.octetStringValue(value)) : Der.seq(Der.oidValue(oid), Der.octetStringValue(value))
    }

    private static func serialInteger(_ serial: [UInt8]) -> [UInt8] {
        precondition(serial.count == 16 && serial[0] & 0x80 == 0 && serial.contains { $0 != 0 }, "a serial is 16 bytes, high bit cleared, not zero")
        return Der.integerUnsigned(serial)
    }

    private static func tbs(serial: [UInt8], issuer: [UInt8], notBefore: Int64, notAfter: [UInt8], subject: [UInt8], spki: [UInt8], extensions: [[UInt8]]) -> [UInt8] {
        Der.seq(Der.explicit(0, Der.integerValue(2)), serialInteger(serial), ecdsaSha256AlgId, issuer, Der.seq(Der.time(notBefore), notAfter), subject, spki,
                Der.explicit(3, Der.tlv(Der.sequence, Array(extensions.joined()))))
    }

    public static func nodeTbs(nikSpki: [UInt8], serial: [UInt8], createdEpochSec: Int64) -> [UInt8] {
        precondition(SpkiP256.strict(nikSpki) != nil, "not a strict P-256 SPKI")
        let n = nodeName(nikSpki)
        let keyCertSign = Der.bitStringValue([0x04], unusedBits: 2)
        return tbs(serial: serial, issuer: n, notBefore: createdEpochSec - backdateSec, notAfter: Der.generalizedTimeValue(nodeNotAfterEpochSec), subject: n, spki: nikSpki,
                   extensions: [
                    ext(Oids.basicConstraints, critical: true, Der.seq(Der.booleanValue(true), Der.integerValue(0))),
                    ext(Oids.keyUsage, critical: true, keyCertSign),
                    ext(Oids.subjectKeyId, critical: false, Der.octetStringValue(subjectKeyId(nikSpki))),
                   ])
    }

    public static func leafTbs(nikSpki: [UInt8], leafSpki: [UInt8], serial: [UInt8], nowEpochSec: Int64) -> [UInt8] {
        precondition(SpkiP256.strict(nikSpki) != nil && SpkiP256.strict(leafSpki) != nil, "not a strict P-256 SPKI")
        let digitalSignature = Der.bitStringValue([0x80], unusedBits: 7)
        return tbs(serial: serial, issuer: nodeName(nikSpki), notBefore: nowEpochSec - backdateSec, notAfter: Der.time(nowEpochSec + leafLifetimeSec),
                   subject: name("asom-session", nikSpki), spki: leafSpki,
                   extensions: [
                    ext(Oids.basicConstraints, critical: true, Der.seq()),
                    ext(Oids.keyUsage, critical: true, digitalSignature),
                    ext(Oids.extKeyUsage, critical: false, Der.seq(Der.oidValue(Oids.serverAuth), Der.oidValue(Oids.clientAuth))),
                    ext(Oids.authorityKeyId, critical: false, Der.seq(Der.implicitPrimitive(0, subjectKeyId(nikSpki)))),
                   ])
    }

    /// `ECDSA-Sig-Value ::= SEQUENCE { r INTEGER, s INTEGER }` from a raw 64-byte `r||s`.
    public static func sigRawToDer(_ raw: [UInt8]) -> [UInt8]? {
        guard raw.count == 64 else { return nil }
        return Der.seq(Der.integerUnsigned(Array(raw[0..<32])), Der.integerUnsigned(Array(raw[32..<64])))
    }

    /// `Certificate ::= SEQUENCE { tbs, ecdsa-with-SHA256, BIT STRING (DER ECDSA-Sig-Value) }` from a raw 64-byte `r||s`.
    public static func assemble(tbs: [UInt8], signatureRaw: [UInt8]) -> [UInt8]? {
        guard let der = sigRawToDer(signatureRaw) else { return nil }
        return Der.seq(tbs, ecdsaSha256AlgId, Der.bitStringValue(der))
    }
}
