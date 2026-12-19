// Issuing the node certificate and the session leaf from the NIK (trust.md 2.4). The NIK's private key never leaves its holder: on a device the holder is the
// Secure Enclave (or a Keychain key), and this code only asks it to sign the exact TBS bytes of the fixed templates.

/// The holder of the node identity key (NIK): ECDSA P-256, the signature returned as raw 64-byte r||s over SHA-256 of the message.
public protocol NikSigner: Sendable {
    var spki: [UInt8] { get }
    var keyTier: KeyTier { get }
    func signRaw(_ message: [UInt8]) throws -> [UInt8]
}

public extension NikSigner {
    var pin: Pin {
        guard case let .ok(p) = Pin.fromSpki(spki, productionKeys: true) else { preconditionFailure("the NIK is not a strict, non-test P-256 key") }
        return p
    }
}

public enum IssuerError: Error, Equatable { case signatureShape }

public enum Issuer {
    /// The self-signed node certificate, `serial` 16 random bytes with the high bit cleared.
    public static func nodeCertificate(nik: NikSigner, serial: [UInt8], createdEpochSec: Int64) throws -> [UInt8] {
        let tbs = CertTemplates.nodeTbs(nikSpki: nik.spki, serial: serial, createdEpochSec: createdEpochSec)
        guard let cert = CertTemplates.assemble(tbs: tbs, signatureRaw: try nik.signRaw(tbs)) else { throw IssuerError.signatureShape }
        return cert
    }

    /// The session leaf for `leafSpki`, valid from one hour ago for 14 days. The chain a peer receives is `[leaf, node]`.
    public static func leafCertificate(nik: NikSigner, leafSpki: [UInt8], serial: [UInt8], nowEpochSec: Int64) throws -> [UInt8] {
        let tbs = CertTemplates.leafTbs(nikSpki: nik.spki, leafSpki: leafSpki, serial: serial, nowEpochSec: nowEpochSec)
        guard let cert = CertTemplates.assemble(tbs: tbs, signatureRaw: try nik.signRaw(tbs)) else { throw IssuerError.signatureShape }
        return cert
    }

    /// Time left before a leaf should be replaced: it is renewed once less than 2 days remain (the handshake always carries a leaf valid for the session's 30 minutes).
    public static let renewBeforeExpirySec: Int64 = 2 * 24 * 3600
}
