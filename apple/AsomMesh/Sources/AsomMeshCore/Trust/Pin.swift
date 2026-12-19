// `pin = SHA-256(DER SubjectPublicKeyInfo of the NIK)`: the only authentication input (trust.md 2.3).
#if canImport(CryptoKit)
import CryptoKit
#else
import Crypto
#endif

/// The one public-key encoding on the wire: SubjectPublicKeyInfo DER, exactly 91 bytes of an uncompressed P-256 point.
public enum SpkiP256 {
    public static let prefix: [UInt8] = [
        0x30, 0x59, 0x30, 0x13, 0x06, 0x07, 0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x02, 0x01,
        0x06, 0x08, 0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x03, 0x01, 0x07, 0x03, 0x42, 0x00,
    ]
    public static let length = 91

    /// The public key of a strict 91-byte SPKI, or nil (wrong length, prefix, compressed point, other curve, off-curve point).
    public static func strict(_ spki: [UInt8]) -> P256.Signing.PublicKey? {
        guard spki.count == length, Array(spki[0..<prefix.count]) == prefix, spki[prefix.count] == 0x04 else { return nil }
        return try? P256.Signing.PublicKey(x963Representation: Array(spki[prefix.count...]))
    }

    public static func encode(_ key: P256.Signing.PublicKey) -> [UInt8] { prefix + Array(key.x963Representation) }
}

public enum PinReject: String, Sendable { case algUnsupported = "ALG_UNSUPPORTED", testOnlyKey = "TEST_ONLY_KEY" }

public enum PinImport: Sendable {
    case ok(Pin)
    case reject(PinReject)
}

public struct Pin: Sendable, Hashable, CustomStringConvertible {
    public static let length = 32
    public static let testOnlyNodeIds: Set<String> = [
        "vaw93hb8yBZTX2LebYgzri1pfOnBlRIILoBLiyK_eN4",
        "idgZ8sjS2Fz_gsDBjfMRF3rH08Z6lwdee3U3OoPlVGE",
        "Ees1kUrYV_JxZfeLes0ifZTbzDZgbHOzSicMPUhhxlA",
        "Fs7m5h_0Asnep04eOQ30T6BtAI6rXroeBjGk82GQWj8",
    ]

    private let storage: [UInt8]
    private init(unchecked: [UInt8]) { storage = unchecked }

    public func bytes() -> [UInt8] { storage }
    public var nodeId: String { Base64Strict.encodeURL(storage) }
    public var nodeTag: String { Pin.nodeTag(of: storage) }
    public var display: String {
        let t = Array(nodeTag.uppercased())
        return stride(from: 0, to: t.count, by: 4).map { String(t[$0..<min($0 + 4, t.count)]) }.joined(separator: "-")
    }
    public var description: String { "Pin(\(nodeTag))" }

    /// Both arguments must be whole pins: a value of another length is never equal to a pin, whatever its prefix.
    public func equalsConstantTime(_ other: Pin) -> Bool { Hashes.constantTimeEquals(storage, other.storage) }

    public static func ofHash(_ hash: [UInt8]) -> Pin? { hash.count == length ? Pin(unchecked: hash) : nil }

    /// The pin of a strict 91-byte P-256 SPKI. The TEST-ONLY keys are refused when `productionKeys`.
    public static func fromSpki(_ spki: [UInt8], productionKeys: Bool = true) -> PinImport {
        guard SpkiP256.strict(spki) != nil else { return .reject(.algUnsupported) }
        let pin = Pin(unchecked: Hashes.sha256(spki))
        if productionKeys && testOnlyNodeIds.contains(pin.nodeId) { return .reject(.testOnlyKey) }
        return .ok(pin)
    }

    /// `nodeId` (43 characters of base64url) back to a pin; nil for any other text.
    public static func fromNodeId(_ nodeId: String) -> Pin? {
        guard nodeId.utf8.count == 43, let b = Base64Strict.decodeURLNoPad(nodeId), b.count == length else { return nil }
        return Pin(unchecked: b)
    }

    private static let alphabet = Array("abcdefghijklmnopqrstuvwxyz234567")

    /// First 16 characters of lowercase base32 of the pin (80 bits). Display only; never for authorisation.
    public static func nodeTag(of pin: [UInt8]) -> String {
        var out = ""
        var buffer: UInt32 = 0
        var bits = 0
        for byte in pin {
            buffer = (buffer << 8) | UInt32(byte)
            bits += 8
            while bits >= 5 {
                out.append(alphabet[Int((buffer >> UInt32(bits - 5)) & 31)])
                bits -= 5
            }
            buffer &= (1 << UInt32(bits)) - 1
        }
        if bits > 0 { out.append(alphabet[Int((buffer << UInt32(5 - bits)) & 31)]) }
        return String(out.prefix(16))
    }
}
