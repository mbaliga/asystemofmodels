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

/// Where Keychain items go. `platform` is production: iOS and a signed macOS app (data-protection keychain where the app carries the entitlement; the Secure Enclave
/// NIK is unchanged). `ciFileKeychain` is a clearly labelled TEST/CI tier for an unsigned macOS process (swift test on a hosted runner) that has no keychain-access-groups
/// entitlement and so cannot use the data-protection keychain (errSecMissingEntitlement, -34018): items go to ONE explicitly named legacy file keychain, the throwaway
/// keychain the CI step created. It is selected only by `ASOM_MESH_KEYCHAIN_TIER=ci-file-keychain` plus `ASOM_MESH_KEYCHAIN_PATH`, exists on macOS only, and is never chosen by
/// any code path of the app. `label` is what evidence must record.
public enum KeychainTier: Equatable, Sendable {
    case platform
    case ciFileKeychain(path: String)

    public static let switchName = "ASOM_MESH_KEYCHAIN_TIER"
    public static let pathName = "ASOM_MESH_KEYCHAIN_PATH"
    public static let ciValue = "ci-file-keychain"

    public static func fromEnvironment(_ env: [String: String] = ProcessInfo.processInfo.environment) -> KeychainTier {
        #if os(macOS)
        if env[switchName] == ciValue, let path = env[pathName], !path.isEmpty { return .ciFileKeychain(path: path) }
        #endif
        return .platform
    }

    /// For the evidence: which tier this process ran in.
    public var label: String {
        switch self {
        case .platform: return "platform (production tier)"
        case let .ciFileKeychain(path): return "TEST/CI ONLY: explicit legacy file keychain " + path
        }
    }

    #if os(macOS)
    /// Query attributes that pin an add (`kSecUseKeychain`) or a search (`kSecMatchSearchList`) to the CI keychain; empty on the platform tier.
    func target(forAdd: Bool) throws -> [CFString: Any] {
        guard case let .ciFileKeychain(path) = self else { return [:] }
        var kc: SecKeychain?
        let st = SecKeychainOpen(path, &kc)
        guard st == errSecSuccess, let kc else { throw IdentityError.keychain(st) }
        return forAdd ? [kSecUseKeychain: kc, kSecUseDataProtectionKeychain: false] : [kSecMatchSearchList: [kc] as CFArray]
    }
    #else
    func target(forAdd: Bool) throws -> [CFString: Any] { [:] }
    #endif
}

/// Thin Keychain access for generic-password items that hold key material or a certificate.
enum KeychainItem {
    static func base(service: String, account: String) -> [CFString: Any] {
        [kSecClass: kSecClassGenericPassword, kSecAttrService: service, kSecAttrAccount: account, kSecAttrSynchronizable: kCFBooleanFalse as Any]
    }

    /// The CI tier drops the two data-protection attributes (they are what -34018 rejects) and names its keychain; the platform tier is unchanged.
    private static func shaped(_ q: [CFString: Any], tier: KeychainTier, forAdd: Bool) throws -> [CFString: Any] {
        guard tier != .platform else { return q }
        var r = q
        r[kSecAttrSynchronizable] = nil
        return r.merging(try tier.target(forAdd: forAdd)) { a, _ in a }
    }

    static func read(service: String, account: String, tier: KeychainTier = .fromEnvironment()) throws -> Data? {
        var q = base(service: service, account: account)
        q[kSecReturnData] = true
        q[kSecMatchLimit] = kSecMatchLimitOne
        var out: CFTypeRef?
        let st = SecItemCopyMatching(try shaped(q, tier: tier, forAdd: false) as CFDictionary, &out)
        if st == errSecItemNotFound { return nil }
        guard st == errSecSuccess, let d = out as? Data else { throw IdentityError.keychain(st) }
        return d
    }

    static func write(service: String, account: String, data: Data, tier: KeychainTier = .fromEnvironment()) throws {
        var q = base(service: service, account: account)
        SecItemDelete(try shaped(q, tier: tier, forAdd: false) as CFDictionary)
        q[kSecValueData] = data
        if tier == .platform { q[kSecAttrAccessible] = kSecAttrAccessibleWhenUnlockedThisDeviceOnly }
        let st = SecItemAdd(try shaped(q, tier: tier, forAdd: true) as CFDictionary, nil)
        guard st == errSecSuccess else { throw IdentityError.keychain(st) }
    }

    static func delete(service: String, account: String, tier: KeychainTier = .fromEnvironment()) {
        guard let q = try? shaped(base(service: service, account: account), tier: tier, forAdd: false) else { return }
        SecItemDelete(q as CFDictionary)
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
    private let tier: KeychainTier
    private let lock = NSLock()
    private var cached: (identity: SecIdentity, node: SecCertificate, notAfter: Int64)?
    /// CI tier only: the labels of the key/certificate pairs this leaf minted, so each mint is found by its own unique label and removed on renewal and on teardown.
    private var ciMintedLabels: [String] = []

    deinit { teardown() }

    /// Removes every key and certificate this leaf added to the CI file keychain (no-op on the platform tier, whose single `service.leaf` pair is replaced in place).
    public func teardown() {
        #if os(macOS)
        lock.withLock {
            for l in ciMintedLabels { AppleLeaf.purge(label: l, tier: tier) }
            ciMintedLabels = []
        }
        #endif
    }

    public init(nik: NikSigner, service: String = "xyz.mdhv.asom.mesh", tier: KeychainTier = .fromEnvironment()) {
        self.nik = nik
        self.service = service
        self.tier = tier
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
            var label = service + ".leaf"
            #if os(macOS)
            if case .ciFileKeychain = tier {
                // Every mint in the shared CI keychain gets its OWN label (and so its own application tag): the previous mint's pair is removed, and the identity is resolved from this
                // mint's exact certificate below, so a second leaf in the same process can never be paired with a stale key or certificate of an earlier one.
                for l in ciMintedLabels { AppleLeaf.purge(label: l, tier: tier) }
                label += "." + UUID().uuidString
                ciMintedLabels = [label]
            }
            #endif
            let nodeDer = try Issuer.nodeCertificate(nik: nik, serial: randomSerial(), createdEpochSec: nowEpochSec)
            #if os(macOS)
            // TEST/CI tier: the leaf key is CREATED inside the CI file keychain (see ciPermanentKey), never imported into it as a reference.
            var ciKey: P256.Signing.PublicKey?
            if case .ciFileKeychain = tier { ciKey = try AppleLeaf.ciPermanentKey(label: label, tier: tier) }
            #else
            let ciKey: P256.Signing.PublicKey? = nil
            #endif
            let leafKey: P256.Signing.PrivateKey? = ciKey == nil ? P256.Signing.PrivateKey() : nil
            guard let leafPub = ciKey ?? leafKey?.publicKey else { throw IdentityError.keyUnusable }
            let leafDer = try Issuer.leafCertificate(nik: nik, leafSpki: SpkiP256.encode(leafPub), serial: randomSerial(), nowEpochSec: nowEpochSec)
            guard let node = SecCertificateCreateWithData(nil, Data(nodeDer) as CFData), let leaf = SecCertificateCreateWithData(nil, Data(leafDer) as CFData) else { throw IdentityError.certificate }
            let identity = try AppleLeaf.makeIdentity(key: leafKey, cert: leaf, label: label, tier: tier)
            cached = (identity, node, nowEpochSec + CertTemplates.leafLifetimeSec)
            return (identity, node)
        }
    }

    /// Adds the key and the certificate to the Keychain (this device only) and asks for the identity that pairs them.
    #if os(macOS)
    /// TEST/CI tier only. Hosted run 155695523351 showed `SecItemAdd` of a `SecKey` REFERENCE (`kSecValueRef`, a key made with `SecKeyCreateWithData`) fails in an unsigned
    /// process in every variant (-34018 plain; -25304 with the data-protection keychain off or the CI keychain named) while generic-password adds into that same keychain
    /// succeed. So the CI tier never adds a key: it asks Security to CREATE a permanent P-256 key directly inside the CI file keychain (legacy file keychains accept that
    /// unsigned) and returns its public half. `makeIdentity` then adds only the certificate and the identity query pairs the two. UNVERIFIED on a runner until the next CI run.
    static func ciPermanentKey(label: String, tier: KeychainTier) throws -> P256.Signing.PublicKey {
        guard let kc = try tier.target(forAdd: true)[kSecUseKeychain] else { throw IdentityError.keyUnusable }
        let tag = Data(label.utf8)
        var params: [CFString: Any] = [
            kSecAttrKeyType: kSecAttrKeyTypeECSECPrimeRandom, kSecAttrKeySizeInBits: 256, kSecAttrIsPermanent: true, kSecUseKeychain: kc, kSecAttrLabel: label, kSecAttrApplicationTag: tag,
        ]
        // HYPOTHESIS (UNVERIFIED, hosted run 156266036576): the TLS handshake fails after the key was minted, which is where the key is first USED (CertificateVerify). A legacy
        // file-keychain key made by an unsigned process is bound to that process's code identity; an access object with a nil trusted-application list lets any application use it
        // without a prompt. TEST/CI tier only; the platform tier never reaches this function.
        var access: SecAccess?
        if SecAccessCreate(label as CFString, nil, &access) == errSecSuccess, let access { params[kSecAttrAccess] = access }
        var err: Unmanaged<CFError>?
        guard let priv = SecKeyCreateRandomKey(params as CFDictionary, &err) else {
            let code = err.map { CFErrorGetCode($0.takeRetainedValue()) } ?? Int(errSecParam)
            throw IdentityError.keychain(Int32(truncatingIfNeeded: code))
        }
        guard let pub = SecKeyCopyPublicKey(priv), let raw = SecKeyCopyExternalRepresentation(pub, nil) as Data?, let key = try? P256.Signing.PublicKey(x963Representation: raw) else { throw IdentityError.keyUnusable }
        return key
    }
    #endif

    #if os(macOS)
    /// Deletes every key and certificate carrying `label` from the CI keychain (all matches: one query per class, repeated until none is left).
    static func purge(label: String, tier: KeychainTier) {
        guard let search = try? tier.target(forAdd: false) else { return }
        for cls in [kSecClassKey, kSecClassCertificate] {
            var n = 0
            while n < 8, SecItemDelete([kSecClass: cls, kSecAttrLabel: label].merging(search) { a, _ in a } as CFDictionary) == errSecSuccess { n += 1 }
        }
    }
    #endif

    private static func makeIdentity(key: P256.Signing.PrivateKey?, cert: SecCertificate, label: String, tier: KeychainTier) throws -> SecIdentity {
        let search = try tier.target(forAdd: false)
        var secKeyToAdd: SecKey?
        if let key {
            let attrs: [CFString: Any] = [kSecAttrKeyType: kSecAttrKeyTypeECSECPrimeRandom, kSecAttrKeyClass: kSecAttrKeyClassPrivate, kSecAttrKeySizeInBits: 256]
            var err: Unmanaged<CFError>?
            guard let k = SecKeyCreateWithData(key.x963Representation as CFData, attrs as CFDictionary, &err) else { throw IdentityError.keyUnusable }
            secKeyToAdd = k
        }
        for cls in (key == nil ? [kSecClassCertificate] : [kSecClassKey, kSecClassCertificate]) { SecItemDelete([kSecClass: cls, kSecAttrLabel: label].merging(search) { a, _ in a } as CFDictionary) }
        // iOS (and a macOS process that carries a keychain-access-groups entitlement) uses the data-protection keychain: `kSecAttrAccessible` and `kSecAttrSynchronizable`
        // belong to it. An unsigned macOS process (swift test, the CI integration run) gets errSecMissingEntitlement (-34018) from SecItemAdd for them. The 2026-12-12 triage
        // dropped the two attributes and relied on the default file keychain; hosted run 155171793922 showed that SecItemAdd of the key STILL answers -34018 with a
        // throwaway default keychain created and unlocked. The cause is not established from that log (no probe existed), so the CI tier names its keychain explicitly
        // (`kSecUseKeychain`, `kSecUseDataProtectionKeychain: false`) and `KeychainDiagnostics.probe` records which variant the runner accepts.
        #if os(macOS)
        let tierAttrs: [CFString: Any] = [:]
        #else
        let tierAttrs: [CFString: Any] = [kSecAttrAccessible: kSecAttrAccessibleWhenUnlockedThisDeviceOnly, kSecAttrSynchronizable: kCFBooleanFalse as Any]
        #endif
        let addTarget = try tier.target(forAdd: true)
        var st: OSStatus = errSecSuccess
        if let secKeyToAdd {  // nil in the CI tier: the key was created permanent in the CI keychain (ciPermanentKey)
            let addKey: [CFString: Any] = [kSecClass: kSecClassKey, kSecValueRef: secKeyToAdd, kSecAttrLabel: label].merging(tierAttrs) { a, _ in a }.merging(addTarget) { a, _ in a }
            st = SecItemAdd(addKey as CFDictionary, nil)
            guard st == errSecSuccess else { throw IdentityError.keychain(st) }
        }
        let addCert: [CFString: Any] = [kSecClass: kSecClassCertificate, kSecValueRef: cert, kSecAttrLabel: label].merging(tierAttrs) { a, _ in a }.merging(addTarget) { a, _ in a }
        st = SecItemAdd(addCert as CFDictionary, nil)
        guard st == errSecSuccess else { throw IdentityError.keychain(st) }
        #if os(macOS)
        if key == nil, let kcs = search[kSecMatchSearchList] {
            // CI tier: pair THIS certificate with the key whose public-key hash matches it, searched in the CI keychain only (no label lookup that could return another mint's identity).
            var id: SecIdentity?
            let ist = SecIdentityCreateWithCertificate(kcs as CFTypeRef, cert, &id)
            guard ist == errSecSuccess, let id else { throw IdentityError.keychain(ist) }
            return id
        }
        #endif
        let query: [CFString: Any] = [kSecClass: kSecClassIdentity, kSecAttrLabel: label, kSecReturnRef: true, kSecMatchLimit: kSecMatchLimitOne].merging(search) { a, _ in a }
        var out: CFTypeRef?
        st = SecItemCopyMatching(query as CFDictionary, &out)
        guard st == errSecSuccess, let ref = out else { throw IdentityError.keychain(st) }
        return ref as! SecIdentity  // swiftlint:disable:this force_cast
    }
}
/// Decisive diagnostics for a Keychain failure: tries the same SecKey add under each variant and reports each OSStatus, so a CI log says which variant a runner accepts.
/// Test and CI use only (it adds, then deletes, throwaway items); nothing in the app calls it.
public enum KeychainDiagnostics {
    public static func probe(tier: KeychainTier = .fromEnvironment()) -> [String] {
        #if os(macOS)
        var lines = ["tier: " + tier.label]
        var kc: SecKeychain?
        lines.append("SecKeychainCopyDefault: \(SecKeychainCopyDefault(&kc))")
        if let kc { var status: UInt32 = 0; lines.append("default keychain status \(SecKeychainGetStatus(kc, &status)) flags \(status)") }
        let attrs: [CFString: Any] = [kSecAttrKeyType: kSecAttrKeyTypeECSECPrimeRandom, kSecAttrKeyClass: kSecAttrKeyClassPrivate, kSecAttrKeySizeInBits: 256]
        var variants: [(String, [CFString: Any])] = [("plain", [:]), ("data-protection=false", [kSecUseDataProtectionKeychain: false])]
        if let target = try? KeychainTier.ciFileKeychain(path: ProcessInfo.processInfo.environment[KeychainTier.pathName] ?? "").target(forAdd: true), tier != .platform {
            variants.append(("explicit keychain", target))
        }
        for (name, extra) in variants {
            let label = "xyz.mdhv.asom.mesh.probe." + UUID().uuidString
            guard let k = SecKeyCreateWithData(P256.Signing.PrivateKey().x963Representation as CFData, attrs as CFDictionary, nil) else { lines.append("\(name): SecKeyCreateWithData failed"); continue }
            let st = SecItemAdd([kSecClass: kSecClassKey, kSecValueRef: k, kSecAttrLabel: label].merging(extra) { a, _ in a } as CFDictionary, nil)
            lines.append("key add [\(name)]: \(st) \(SecCopyErrorMessageString(st, nil) as String? ?? "")")
            SecItemDelete([kSecClass: kSecClassKey, kSecAttrLabel: label].merging(extra.filter { $0.key as String != kSecUseKeychain as String }) { a, _ in a } as CFDictionary)
            let gp = "probe." + UUID().uuidString
            let gst = SecItemAdd([kSecClass: kSecClassGenericPassword, kSecAttrService: gp, kSecAttrAccount: gp, kSecValueData: Data([1])].merging(extra) { a, _ in a } as CFDictionary, nil)
            lines.append("generic-password add [\(name)]: \(gst)")
            SecItemDelete([kSecClass: kSecClassGenericPassword, kSecAttrService: gp, kSecAttrAccount: gp] as CFDictionary)
        }
        lines += probeCreatedKeyAndPkcs12(tier: tier)
        return lines
        #else
        return ["tier: " + tier.label + " (probe is macOS-only)"]
        #endif
    }

    /// Decisive pre-dial diagnostics for a minted identity: the keychain's lock state, whether its private key can SIGN (the first thing a TLS 1.3 client does with it), the key's
    /// attributes and ACL entry count. Test and CI use only. Reports each OSStatus; never prints key material.
    public static func identityProbe(_ identity: SecIdentity, tier: KeychainTier = .fromEnvironment()) -> [String] {
        #if os(macOS)
        var lines = ["tier: " + tier.label]
        func msg(_ st: OSStatus) -> String { "\(st) " + (SecCopyErrorMessageString(st, nil) as String? ?? "") }
        if let kc = try? tier.target(forAdd: true)[kSecUseKeychain] {
            var status: UInt32 = 0
            let kcRef = kc as! SecKeychain  // swiftlint:disable:this force_cast
            lines.append("CI keychain status \(msg(SecKeychainGetStatus(kcRef, &status))) flags \(status) (1 unlocked, 2 readable, 4 writable)")
        }
        var key: SecKey?
        let kst = SecIdentityCopyPrivateKey(identity, &key)
        lines.append("SecIdentityCopyPrivateKey: " + msg(kst))
        guard let key else { return lines }
        if let a = SecKeyCopyAttributes(key) as? [String: Any] {
            lines.append("key attrs: type=\(a[kSecAttrKeyType as String] ?? "?") bits=\(a[kSecAttrKeySizeInBits as String] ?? "?") permanent=\(a[kSecAttrIsPermanent as String] ?? "?") canSign=\(a[kSecAttrCanSign as String] ?? "?") tokenID=\(a[kSecAttrTokenID as String] ?? "none")")
        }
        for alg in [SecKeyAlgorithm.ecdsaSignatureMessageX962SHA256, .ecdsaSignatureDigestX962SHA256] {
            let supported = SecKeyIsAlgorithmSupported(key, .sign, alg)
            var err: Unmanaged<CFError>?
            let msgData = Data(repeating: 7, count: alg == .ecdsaSignatureDigestX962SHA256 ? 32 : 40) as CFData
            let sig = SecKeyCreateSignature(key, alg, msgData, &err)
            let detail = sig != nil ? "ok (\((sig! as Data).count) bytes)" : "FAILED " + (err.map { "\(CFErrorGetCode($0.takeRetainedValue()))" } ?? "no CFError")
            lines.append("sign [\(alg.rawValue as String)] supported=\(supported): " + detail)
        }
        var acl: SecAccess?
        if SecKeychainItemCopyAccess(unsafeBitCast(key, to: SecKeychainItem.self), &acl) == errSecSuccess, let acl {  // a SecKey is a SecKeychainItem on macOS
            var list: CFArray?
            let lst = SecAccessCopyACLList(acl, &list)
            lines.append("key ACL entries: \(lst == errSecSuccess ? String((list as? [Any])?.count ?? -1) : msg(lst))")
        } else {
            lines.append("key ACL: not readable")
        }
        return lines
        #else
        return ["identity probe is macOS-only"]
        #endif
    }

    #if os(macOS)
    /// A THROWAWAY P-256 key and self-signed certificate (CN=asom-probe-throwaway) as a PKCS#12 (password `probe`, made with openssl -legacy). It protects nothing: it exists only so the
    /// PKCS#12 import variants below have something to import. Never used for a real identity.
    private static let throwawayP12 = "MIIDkgIBAzCCA1gGCSqGSIb3DQEHAaCCA0kEggNFMIIDQTCCAjcGCSqGSIb3DQEHBqCCAigwggIkAgEAMIICHQYJKoZIhvcNAQcBMBwGCiqGSIb3DQEMAQYwDgQI482/2iBKhkMCAggAgIIB8D1Atz0JLiXZbNsOValqLzH3mhcCZvgUhu+2AIrL3guj+pT/dfjqRBY6s3Tk2Ox8XSQv+8akQfeUsKRofktoh4q/yUFmXNMocZgu2n/73uT1HMo5raLNWdo884Jy4Cz4d4oUEB/yz7NukHW/H+nar6ZG4vtfJFZeIwprstQjmI+U/R9BMjqIw8WCziSjnMs2LPl2LWcetWwIW1h3a36jzAipTrvryp2qh6l/yyWUMKJLQf0N677IDRzh3zSMv9UqGtGpv4cAtcvF4LBO+LGq2M0iZYEDG4PaTc0z4CzdN4JS4JqQfAcZgJSXupVj4UVRJCso55x6AQ+ccAlzT9q9ayvwNk69F5D9QePFgS4V8P/5u4TsuYq1THeznpQCkBD778ARFT2dg049DTfFDAaUzxy0sgDxfhZv1UK83KQpbMfQZZWOFReBDalxMbKE6uq4KD0fGq24RxQmXyM5vwdtdKc1fE3jKXx0MoKGSuCvEP6e0LR4pV2xSncAQ4OAvvggl6J6F4fTOJGHXf4yAfND8Nq63gsu9H6OJ/lzWIasU6IH+nCHKQUZNiAc2f92ZTniXLHmYcCdBiCE63/c3R9p/Qq7kdPrRbw7m8iDlPymTjiI4nuZjQK54hWm7DD/qMFbIQFNKdyNxe2D87wJOyuZmEAwggECBgkqhkiG9w0BBwGggfQEgfEwge4wgesGCyqGSIb3DQEMCgECoIG0MIGxMBwGCiqGSIb3DQEMAQMwDgQIoXr0tfI63WQCAggABIGQ3mWEDNyhhAY50YjI4ELJYmn0i9EDW422fRyrTr5xl6Sprmi11HSQSiIgyRwa0xxsp1gavDAuBzxJnOzYv7g3Mgfy/UbaSFdX8OdafQax8q4rRGLcs/XN2WeojJboP3EbaBpJlc41kaC+UKdFaCIheWRmq5VraQ3Mest8hJtmEJqwgZpIedYws9AjdZaBhfCBMSUwIwYJKoZIhvcNAQkVMRYEFKnhTq6yhIQ4oUymhCd0EiMDwIy0MDEwITAJBgUrDgMCGgUABBSyY3MoTiJkpo+B/tBYPy+xoibAmQQId2l5XAUZVasCAggA"

    /// Variants for the CI tier decision: (a) the key CREATED permanent in the explicit keychain (the route `AppleLeaf.ciPermanentKey` takes) and its lookup, (b) a PKCS#12 import
    /// with `kSecImportToMemoryOnly` (no keychain write at all), (c) a PKCS#12 import into the explicit keychain.
    static func probeCreatedKeyAndPkcs12(tier: KeychainTier) -> [String] {
        var lines: [String] = []
        func msg(_ st: OSStatus) -> String { "\(st) " + (SecCopyErrorMessageString(st, nil) as String? ?? "") }
        if tier != .platform, let kc = try? tier.target(forAdd: true)[kSecUseKeychain] {
            let label = "xyz.mdhv.asom.mesh.probe." + UUID().uuidString
            let params: [CFString: Any] = [kSecAttrKeyType: kSecAttrKeyTypeECSECPrimeRandom, kSecAttrKeySizeInBits: 256, kSecAttrIsPermanent: true, kSecUseKeychain: kc, kSecAttrLabel: label,
                                           kSecAttrApplicationTag: Data(label.utf8)]
            var err: Unmanaged<CFError>?
            if let k = SecKeyCreateRandomKey(params as CFDictionary, &err) {
                lines.append("SecKeyCreateRandomKey permanent [explicit keychain]: ok, public key " + (SecKeyCopyPublicKey(k) == nil ? "MISSING" : "present"))
                var out: CFTypeRef?
                let q: [CFString: Any] = [kSecClass: kSecClassKey, kSecAttrLabel: label, kSecReturnRef: true, kSecMatchLimit: kSecMatchLimitOne, kSecMatchSearchList: [kc] as CFArray]
                lines.append("  find that key by label with kSecMatchSearchList: " + msg(SecItemCopyMatching(q as CFDictionary, &out)))
                SecItemDelete([kSecClass: kSecClassKey, kSecAttrLabel: label, kSecMatchSearchList: [kc] as CFArray] as CFDictionary)
            } else {
                let code = err.map { CFErrorGetCode($0.takeRetainedValue()) } ?? -1
                lines.append("SecKeyCreateRandomKey permanent [explicit keychain]: failed, CFError code \(code)")
            }
        }
        guard let der = Data(base64Encoded: throwawayP12) else { return lines + ["pkcs12 probe: embedded blob did not decode"] }
        if #available(macOS 15.0, *) {
            let memOnly: [CFString: Any] = [kSecImportExportPassphrase: "probe", kSecImportToMemoryOnly: true]
            var items: CFArray?
            let mst = SecPKCS12Import(der as CFData, memOnly as CFDictionary, &items)
            var detail = ""
            if mst == errSecSuccess, let first = (items as? [[String: Any]])?.first { detail = first[kSecImportItemIdentity as String] == nil ? " (no identity returned)" : " (identity returned)" }
            lines.append("PKCS12 import [memory only]: " + msg(mst) + detail)
        } else {
            lines.append("PKCS12 import [memory only]: needs macOS 15")
        }
        if tier != .platform, let kc = try? tier.target(forAdd: true)[kSecUseKeychain] {
            var items2: CFArray?
            let kst = SecPKCS12Import(der as CFData, [kSecImportExportPassphrase: "probe", kSecImportExportKeychain: kc] as CFDictionary, &items2)
            lines.append("PKCS12 import [explicit keychain]: " + msg(kst))
        }
        return lines
    }
    #endif
}
#endif
