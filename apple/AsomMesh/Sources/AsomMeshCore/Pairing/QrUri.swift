// The QR payload grammar of trust.md 4.2, strictly:
//   asom-pair-uri = "asom-pair:1?" param *( "&" param )
//   k=<43 b64url: pin_D>  a=<1..4 endpoints>  s=<43 b64url: 32-byte secret>  x=<unix seconds>  n=<pct-encoded UTF-8 name, <= 32 code points>
// Every parameter is required exactly once, in any order; an unknown parameter is refused. The encoder always writes `k a s x n`.

public struct QrPayload: Sendable {
    public let pinD: Pin
    public let endpoints: [QrEndpoint]
    public let secret: [UInt8]
    public let expirySec: Int64
    public let name: String
    public init(pinD: Pin, endpoints: [QrEndpoint], secret: [UInt8], expirySec: Int64, name: String) {
        self.pinD = pinD
        self.endpoints = endpoints
        self.secret = secret
        self.expirySec = expirySec
        self.name = name
    }
}

public enum QrReject: String, Sendable, CaseIterable {
    case tooLong = "TOO_LONG", scheme = "SCHEME", version = "VERSION", syntax = "SYNTAX", missingField = "MISSING_FIELD", duplicateField = "DUPLICATE_FIELD"
    case unknownField = "UNKNOWN_FIELD", badPin = "BAD_PIN", badSecret = "BAD_SECRET", badExpiry = "BAD_EXPIRY", expired = "EXPIRED", expiryTooFar = "EXPIRY_TOO_FAR"
    case endpointCount = "ENDPOINT_COUNT", endpointSyntax = "ENDPOINT_SYNTAX", dnsName = "DNS_NAME", addressNotEligible = "ADDRESS_NOT_ELIGIBLE"
    case badName = "BAD_NAME", nameTooLong = "NAME_TOO_LONG"
}

public enum QrParse: Sendable {
    case ok(QrPayload)
    case reject(QrReject, String)
}

/// Whether S judges `x` against its own clock. `.none` is design T8 and the default from revision 4 (R4-T-10): D's `PAIRING_WINDOW_CLOSED` is
/// authoritative and `x` is only checked for syntax. `.enforce` is the first-built reading, kept for the R0_COMPAT vectors; a scanner never selects it.
public enum QrExpiry: Sendable { case enforce, none }

public enum QrUri {
    public static let prefix = "asom-pair:1?"
    public static let maxEndpoints = 4
    public static let maxNameCodePoints = 32
    public static let maxLength = 2048
    public static let expiryGraceSec: Int64 = 60
    public static let windowSec: Int64 = 120

    private static let unreserved = Set(Array("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~".utf8))

    public static func encode(_ p: QrPayload) -> String {
        precondition((1...maxEndpoints).contains(p.endpoints.count), "1 to 4 endpoints")
        precondition(p.secret.count == PairCrypto.secretLength)
        precondition((1...maxNameCodePoints).contains(p.name.unicodeScalars.count), "name is 1 to 32 code points")
        return prefix + "k=" + p.pinD.nodeId + "&a=" + p.endpoints.map(\.description).joined(separator: ",") + "&s=" + Base64Strict.encodeURL(p.secret) + "&x=" + String(p.expirySec) + "&n=" + percentEncode(p.name)
    }

    public static func percentEncode(_ s: String) -> String {
        var out: [UInt8] = []
        let hex = Array("0123456789ABCDEF".utf8)
        for b in s.utf8 {
            if unreserved.contains(b) {
                out.append(b)
            } else {
                out.append(0x25)
                out.append(hex[Int(b >> 4)])
                out.append(hex[Int(b & 15)])
            }
        }
        return String(decoding: out, as: UTF8.self)
    }

    private static func reject(_ c: QrReject, _ why: String) -> QrParse { .reject(c, why) }

    /// `nowSec`: with `.none` (the default; design T8, R4-T-10) `x` is only checked for syntax. With `.enforce` S accepts a URI while `now < x + 60 s`
    /// and refuses an `x` beyond `now + 120 s + 60 s`.
    public static func parse(_ text: String, nowSec: Int64, policy: AddressPolicy = .mesh, expiry: QrExpiry = .none) -> QrParse {
        if text.utf16.count > maxLength { return reject(.tooLong, "longer than 2048 characters") }
        if !text.hasPrefix("asom-pair:") { return reject(.scheme, "not an asom-pair URI") }
        if !text.hasPrefix(prefix) { return reject(.version, "only version 1 exists") }
        let query = String(text.dropFirst(prefix.count))
        if query.isEmpty { return reject(.missingField, "no parameters") }
        var fields: [String: String] = [:]
        for part in query.split(separator: "&", omittingEmptySubsequences: false) {
            guard let eq = part.firstIndex(of: "="), eq != part.startIndex else { return reject(.syntax, "a parameter has no name or no '='") }
            let key = String(part[part.startIndex..<eq])
            if !["k", "a", "s", "x", "n"].contains(key) { return reject(.unknownField, "unknown parameter") }
            if fields[key] != nil { return reject(.duplicateField, "a parameter is repeated") }
            fields[key] = String(part[part.index(after: eq)...])
        }
        for key in ["k", "a", "s", "x", "n"] where fields[key] == nil { return reject(.missingField, "parameter \(key) is missing") }

        let pinText = fields["k"]!
        guard pinText.utf8.count == 43, let pinBytes = Base64Strict.decodeURLNoPad(pinText), pinBytes.count == 32, let pin = Pin.ofHash(pinBytes) else {
            return reject(.badPin, "k is not 43 base64url characters of a 32-byte pin")
        }
        let secretText = fields["s"]!
        guard secretText.utf8.count == 43, let secret = Base64Strict.decodeURLNoPad(secretText), secret.count == 32 else {
            return reject(.badSecret, "s is not 43 base64url characters of 32 bytes")
        }
        let xu = Array(fields["x"]!.utf8)
        if xu.isEmpty || xu.count > 12 || !xu.allSatisfy({ $0 >= 0x30 && $0 <= 0x39 }) || (xu.count > 1 && xu[0] == 0x30) { return reject(.badExpiry, "x is not plain unix seconds") }
        let x = Int64(fields["x"]!)!
        if expiry == .enforce {
            if nowSec >= x + expiryGraceSec { return reject(.expired, "the pairing window has expired") }
            if x > nowSec + windowSec + expiryGraceSec { return reject(.expiryTooFar, "x is more than a window and a skew allowance ahead") }
        }
        let aText = fields["a"]!
        if aText.isEmpty { return reject(.endpointCount, "no endpoints") }
        let items = aText.split(separator: ",", omittingEmptySubsequences: false).map(String.init)
        if items.count > maxEndpoints { return reject(.endpointCount, "more than 4 endpoints") }
        var endpoints: [QrEndpoint] = []
        for item in items {
            guard let ep = Endpoints.parse(item) else {
                return reject(Endpoints.looksLikeDnsName(item) ? .dnsName : .endpointSyntax, "an endpoint is not an IP literal with a port")
            }
            if !Endpoints.eligible(ep, policy: policy) { return reject(.addressNotEligible, "an endpoint is not a private LAN or overlay-range address") }
            endpoints.append(ep)
        }
        guard let name = decodeName(fields["n"]!) else { return reject(.badName, "n is not strictly pct-encoded UTF-8 without control characters") }
        let cps = name.unicodeScalars.count
        if cps == 0 { return reject(.badName, "n is empty") }
        if cps > maxNameCodePoints { return reject(.nameTooLong, "n is longer than 32 code points") }
        return .ok(QrPayload(pinD: pin, endpoints: endpoints, secret: secret, expirySec: x, name: name))
    }

    private static func hexDigit(_ c: UInt8) -> UInt8? {
        switch c {
        case 0x30...0x39: return c - 0x30
        case 0x61...0x66: return c - 0x61 + 10
        case 0x41...0x46: return c - 0x41 + 10
        default: return nil
        }
    }

    /// Raw characters must be unreserved; everything else must be `%XX` with two hex digits. The bytes must be strict UTF-8.
    public static func decodeName(_ s: String) -> String? {
        let u = Array(s.utf16)
        var bytes: [UInt8] = []
        var i = 0
        while i < u.count {
            let c = u[i]
            if c == 0x25 {
                if i + 2 >= u.count { return nil }
                guard u[i + 1] < 128, u[i + 2] < 128, let hi = hexDigit(UInt8(u[i + 1])), let lo = hexDigit(UInt8(u[i + 2])) else { return nil }
                bytes.append(hi << 4 | lo)
                i += 3
            } else if c < 128, unreserved.contains(UInt8(c)) {
                bytes.append(UInt8(c))
                i += 1
            } else {
                return nil
            }
        }
        // Strict UTF-8 without `String(validating:as:)` (macOS 15 and later only): invalid input decodes to U+FFFD, which is refused below whether it was invalid or literal.
        let text = String(decoding: bytes, as: UTF8.self)
        for sc in text.unicodeScalars {
            let v = sc.value
            if v < 0x20 || (0x7F...0x9F).contains(v) || v == 0x2028 || v == 0x2029 || (0x202A...0x202E).contains(v) || (0x2066...0x2069).contains(v) || v == 0xFFFD { return nil }
        }
        return text
    }
}
