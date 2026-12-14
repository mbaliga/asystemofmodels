// Apple identity: the node identity key (NIK) in the Secure Enclave when there is one, else a Keychain key; the session leaf in the Keychain (T9).
// Every item is `kSecAttrAccessibleWhenUnlockedThisDeviceOnly` and NOT synchronizable: the NIK and the leaf never leave this device and never reach iCloud.
// Evidence level of this file: COMPILED BY CI ONLY (macos-26). It was written on a Linux builder without Swift for Apple platforms; nothing here has run on a
// device or in a simulator. See docs/s3/APPLE_MESH.md, "Verification".
#if canImport(Security) && canImport(CryptoKit)
import AsomMeshCore
import CryptoKit
import Foundation
import Security

public enum IdentityError: Error, Equatable {
    case keychain(Int32)
    case keyUnusable
    case certificate
    case secureEnclaveRequired
}

/// Thin Keychain access for generic-password items that hold key material or a certificate.
enum KeychainItem {
    static func base(service: String, account: String) -> [CFString: Any] {
        [kSecClass: kSecClassGenericPassword, kSecAttrService: service, kSecAttrAccount: account, kSecAttrSynchronizable: kCFBooleanFalse as Any]
    }

    static func read(service: String, account: String) throws -> Data? {
        var q = base(service: service, account: account)
        q[kSecReturnData] = true
        q[kSecMatchLimit] = kSecMatchLimitOne
        var out: CFTypeRef?
        let st = SecItemCopyMatching(q as CFDictionary, &out)
        if st == errSecItemNotFound { return nil }
        guard st == errSecSuccess, let d = out as? Data else { throw IdentityError.keychain(st) }
        return d
    }

    static func write(service: String, account: String, data: Data) throws {
        var q = base(service: service, account: account)
        SecItemDelete(q as CFDictionary)
        q[kSecValueData] = data
        q[kSecAttrAccessible] = kSecAttrAccessibleWhenUnlockedThisDeviceOnly
        let st = SecItemAdd(q as CFDictionary, nil)
        guard st == errSecSuccess else { throw IdentityError.keychain(st) }
    }

    static func delete(service: String, account: String) {
        SecItemDelete(base(service: service, account: account) as CFDictionary)
    }
}

/// Random bytes and the per-install alias key (it names a peer to the calling app without revealing the peer's pin; it never leaves the device).
public enum AppleSecrets {
    public static func randomBytes(_ n: Int) -> [UInt8] {
        var b = [UInt8](repeating: 0, count: n)
        _ = SecRandomCopyBytes(kSecRandomDefault, n, &b)
        return b
    }

    public static func aliasKey(service: String = "xyz.mdhv.asom.mesh") throws -> [UInt8] {
        if let d = try KeychainItem.read(service: service, account: "alias.key"), d.count == 32 { return [UInt8](d) }
        let k = randomBytes(32)
        try KeychainItem.write(service: service, account: "alias.key", data: Data(k))
        return k
    }
}

/// The NIK of this device. `keyTier` is `secure-enclave` when the key lives in the Secure Enclave, `os-keystore` for a Keychain key.
public final class AppleNik: NikSigner, @unchecked Sendable {
    private enum Holder {
        case enclave(SecureEnclave.P256.Signing.PrivateKey)
        case software(P256.Signing.PrivateKey)
    }

    private let holder: Holder
    public let spki: [UInt8]
    public let keyTier: KeyTier

    private init(_ h: Holder) {
        holder = h
        switch h {
        case let .enclave(k):
            spki = SpkiP256.encode(k.publicKey)
            keyTier = .secureEnclave
        case let .software(k):
            spki = SpkiP256.encode(k.publicKey)
            keyTier = .osKeystore
        }
    }

    /// "generated at first mesh enable only" (design): call this when the person turns the mesh on, never at launch.
    public static func openOrCreate(service: String = "xyz.mdhv.asom.mesh", allowSoftwareFallback: Bool = true) throws -> AppleNik {
        if let data = try KeychainItem.read(service: service, account: "nik.enclave"), let k = try? SecureEnclave.P256.Signing.PrivateKey(dataRepresentation: data) { return AppleNik(.enclave(k)) }
        if let data = try KeychainItem.read(service: service, account: "nik.software"), let k = try? P256.Signing.PrivateKey(rawRepresentation: data) { return AppleNik(.software(k)) }
        if SecureEnclave.isAvailable {
            var err: Unmanaged<CFError>?
            guard let access = SecAccessControlCreateWithFlags(nil, kSecAttrAccessibleWhenUnlockedThisDeviceOnly, .privateKeyUsage, &err) else { throw IdentityError.keyUnusable }
            let k = try SecureEnclave.P256.Signing.PrivateKey(accessControl: access)
            try KeychainItem.write(service: service, account: "nik.enclave", data: k.dataRepresentation)
            return AppleNik(.enclave(k))
        }
        guard allowSoftwareFallback else { throw IdentityError.secureEnclaveRequired }
        let k = P256.Signing.PrivateKey()
        try KeychainItem.write(service: service, account: "nik.software", data: k.rawRepresentation)
        return AppleNik(.software(k))
    }

    /// Removes the identity (a factory reset of the mesh: every peer must pair again).
    public static func destroy(service: String = "xyz.mdhv.asom.mesh") {
        KeychainItem.delete(service: service, account: "nik.enclave")
        KeychainItem.delete(service: service, account: "nik.software")
    }

    public func signRaw(_ message: [UInt8]) throws -> [UInt8] {
        switch holder {
        case let .enclave(k): return Array(try k.signature(for: Data(message)).rawRepresentation)
        case let .software(k): return Array(try k.signature(for: Data(message)).rawRepresentation)
        }
    }
}

/// The session leaf (T9): a fresh P-256 key and a 14-day certificate from the NIK, in the Keychain, renewed when less than 2 days remain.
/// The chain presented to a peer is `[leaf, node]`; `identity()` is the `SecIdentity` Network.framework presents as the local identity.
public final class AppleLeaf: @unchecked Sendable {
    private let nik: NikSigner
    private let service: String
    private let lock = NSLock()
    private var cached: (identity: SecIdentity, node: SecCertificate, notAfter: Int64)?

    public init(nik: NikSigner, service: String = "xyz.mdhv.asom.mesh") {
        self.nik = nik
        self.service = service
    }

    private func randomSerial() -> [UInt8] {
        var b = [UInt8](repeating: 0, count: 16)
        _ = SecRandomCopyBytes(kSecRandomDefault, b.count, &b)
        b[0] &= 0x7F
        if b.allSatisfy({ $0 == 0 }) { b[15] = 1 }
        return b
    }

    /// The identity and the node certificate to present, issuing or renewing the leaf when needed.
    public func current(nowEpochSec: Int64) throws -> (identity: SecIdentity, node: SecCertificate) {
        try lock.withLock {
            if let c = cached, c.notAfter - nowEpochSec > Issuer.renewBeforeExpirySec { return (c.identity, c.node) }
            let leafKey = P256.Signing.PrivateKey()
            let nodeDer = try Issuer.nodeCertificate(nik: nik, serial: randomSerial(), createdEpochSec: nowEpochSec)
            let leafDer = try Issuer.leafCertificate(nik: nik, leafSpki: SpkiP256.encode(leafKey.publicKey), serial: randomSerial(), nowEpochSec: nowEpochSec)
            guard let node = SecCertificateCreateWithData(nil, Data(nodeDer) as CFData), let leaf = SecCertificateCreateWithData(nil, Data(leafDer) as CFData) else { throw IdentityError.certificate }
            let identity = try AppleLeaf.makeIdentity(key: leafKey, cert: leaf, label: service + ".leaf")
            cached = (identity, node, nowEpochSec + CertTemplates.leafLifetimeSec)
            return (identity, node)
        }
    }

    /// Adds the key and the certificate to the Keychain (this device only) and asks for the identity that pairs them.
    private static func makeIdentity(key: P256.Signing.PrivateKey, cert: SecCertificate, label: String) throws -> SecIdentity {
        let attrs: [CFString: Any] = [kSecAttrKeyType: kSecAttrKeyTypeECSECPrimeRandom, kSecAttrKeyClass: kSecAttrKeyClassPrivate, kSecAttrKeySizeInBits: 256]
        var err: Unmanaged<CFError>?
        guard let secKey = SecKeyCreateWithData(key.x963Representation as CFData, attrs as CFDictionary, &err) else { throw IdentityError.keyUnusable }
        for cls in [kSecClassKey, kSecClassCertificate] { SecItemDelete([kSecClass: cls, kSecAttrLabel: label] as CFDictionary) }
        // iOS (and any macOS process that carries a keychain-access-groups entitlement) uses the data-protection keychain: `kSecAttrAccessible` and
        // `kSecAttrSynchronizable` belong to it. A macOS process without that entitlement (swift test, the CI integration run, a developer tool) that sets either gets
        // errSecMissingEntitlement (-34018) from SecItemAdd. There the item goes to the default FILE keychain, which is local to the Mac and never iCloud-synced, so the
        // two attributes are left out. Everything else is identical.
        #if os(macOS)
        let tierAttrs: [CFString: Any] = [:]
        #else
        let tierAttrs: [CFString: Any] = [kSecAttrAccessible: kSecAttrAccessibleWhenUnlockedThisDeviceOnly, kSecAttrSynchronizable: kCFBooleanFalse as Any]
        #endif
        let addKey: [CFString: Any] = [kSecClass: kSecClassKey, kSecValueRef: secKey, kSecAttrLabel: label].merging(tierAttrs) { a, _ in a }
        var st = SecItemAdd(addKey as CFDictionary, nil)
        guard st == errSecSuccess else { throw IdentityError.keychain(st) }
        let addCert: [CFString: Any] = [kSecClass: kSecClassCertificate, kSecValueRef: cert, kSecAttrLabel: label].merging(tierAttrs) { a, _ in a }
        st = SecItemAdd(addCert as CFDictionary, nil)
        guard st == errSecSuccess else { throw IdentityError.keychain(st) }
        let query: [CFString: Any] = [kSecClass: kSecClassIdentity, kSecAttrLabel: label, kSecReturnRef: true, kSecMatchLimit: kSecMatchLimitOne]
        var out: CFTypeRef?
        st = SecItemCopyMatching(query as CFDictionary, &out)
        guard st == errSecSuccess, let ref = out else { throw IdentityError.keychain(st) }
        return ref as! SecIdentity  // swiftlint:disable:this force_cast
    }
}
#endif
