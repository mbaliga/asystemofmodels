// Address policy: trust.md 6.6 / R41-T-06 destination eligibility. Applied to EVERY endpoint source (QR, HELLO, user, last-known) before a DIAL row.
//
// PRODUCTION HAS NO LOOPBACK ALLOWANCE. The only way to build a loopback-permitting policy is the `internal` factory below, which a shipping module
// cannot reach: only a test target that does `@testable import AsomMeshCore` can. CI greps that no non-test source mentions it (apple-mesh.yml) and
// that the release build is compiled without `-enable-testing`.

public struct AddressPolicy: Sendable, Equatable {
    public let allowsLoopback: Bool

    private init(allowsLoopback: Bool) { self.allowsLoopback = allowsLoopback }

    /// The production policy: RFC 1918, link-local, fc00::/7, fe80::/10 and (overlay interface only) 100.64.0.0/10. Never loopback.
    public static let mesh = AddressPolicy(allowsLoopback: false)

    /// TEST ONLY. Internal, so it exists for `@testable import` and nowhere else.
    internal static func meshPlusLoopbackForTests() -> AddressPolicy { AddressPolicy(allowsLoopback: true) }
}

/// One endpoint literal: an IP literal and a port, never a DNS name.
public struct QrEndpoint: Sendable, Equatable, Hashable, CustomStringConvertible {
    public let addr: String
    public let port: Int
    public let ipv6: Bool
    public var description: String { ipv6 ? "[\(addr)]:\(port)" : "\(addr):\(port)" }
}

public enum EndpointSource: String, Sendable { case qr, hello, user, lastKnown }

public enum Destination: Sendable, Equatable {
    case eligible
    case refused(String)
}

/// Literal-only endpoint syntax and the address classes an endpoint may have. No resolver is ever called.
public enum Endpoints {
    public static func looksLikeDnsName(_ item: String) -> Bool {
        let host: Substring
        if let i = item.lastIndex(of: ":") { host = item[item.startIndex..<i] } else { host = Substring(item) }
        guard !host.isEmpty, !host.hasPrefix("[") else { return false }
        let u = Array(host.utf8)
        let hasLetter = u.contains { ($0 >= 0x61 && $0 <= 0x7A) || ($0 >= 0x41 && $0 <= 0x5A) }
        return hasLetter && host.unicodeScalars.allSatisfy { $0.properties.isAlphabetic || ($0.value >= 0x30 && $0.value <= 0x39) || $0 == "." || $0 == "-" || $0.properties.numericType != nil }
    }

    public static func parse(_ item: String) -> QrEndpoint? {
        if item.hasPrefix("[") {
            guard let close = item.firstIndex(of: "]") else { return nil }
            let after = item.index(after: close)
            guard after < item.endIndex, item[after] == ":" else { return nil }
            let addr = String(item[item.index(after: item.startIndex)..<close])
            guard let p = port(String(item[item.index(after: after)...])) else { return nil }
            guard let g = ipv6Groups(addr.lowercased()) else { return nil }
            return QrEndpoint(addr: canonicalV6(g), port: p, ipv6: true)
        }
        guard let colon = item.lastIndex(of: ":") else { return nil }
        let addr = String(item[item.startIndex..<colon])
        guard let p = port(String(item[item.index(after: colon)...])) else { return nil }
        guard ipv4Octets(addr) != nil else { return nil }
        return QrEndpoint(addr: addr, port: p, ipv6: false)
    }

    private static func port(_ s: String) -> Int? {
        let u = Array(s.utf8)
        guard !u.isEmpty, u.count <= 5, u.allSatisfy({ $0 >= 0x30 && $0 <= 0x39 }), u.count == 1 || u[0] != 0x30 else { return nil }
        let p = Int(s)!
        return (1...65535).contains(p) ? p : nil
    }

    public static func ipv4Octets(_ s: String) -> [Int]? {
        let parts = s.split(separator: ".", omittingEmptySubsequences: false)
        guard parts.count == 4 else { return nil }
        var out: [Int] = []
        for p in parts {
            let u = Array(p.utf8)
            guard !u.isEmpty, u.count <= 3, u.allSatisfy({ $0 >= 0x30 && $0 <= 0x39 }), u.count == 1 || u[0] != 0x30 else { return nil }
            let v = Int(p)!
            guard v <= 255 else { return nil }
            out.append(v)
        }
        return out
    }

    /// Eight 16-bit groups of a strict IPv6 literal (lowercase hex only, at most one `::`, no zone, no dotted tail), or nil.
    public static func ipv6Groups(_ s: String) -> [Int]? {
        let u = Array(s.utf8)
        guard !u.isEmpty, u.allSatisfy({ ($0 >= 0x30 && $0 <= 0x39) || ($0 >= 0x61 && $0 <= 0x66) || $0 == 0x3A }) else { return nil }
        var dbl: Int?
        var k = 0
        while k + 1 < u.count {
            if u[k] == 0x3A && u[k + 1] == 0x3A {
                if dbl != nil { return nil }
                dbl = k
            }
            k += 1
        }
        // A second "::" overlapping the first (":::") is also refused, as indexOf("::", dbl + 1) would find it.
        if let d = dbl, d + 2 < u.count, u[d + 2] == 0x3A { return nil }
        func groups(_ bytes: ArraySlice<UInt8>) -> [Int]? {
            if bytes.isEmpty { return [] }
            var out: [Int] = []
            for g in bytes.split(separator: 0x3A, omittingEmptySubsequences: false) {
                guard !g.isEmpty, g.count <= 4, let v = Int(String(decoding: g, as: UTF8.self), radix: 16) else { return nil }
                out.append(v)
            }
            return out
        }
        var result = [Int](repeating: 0, count: 8)
        if let d = dbl {
            guard let head = groups(u[0..<d]), let tail = groups(u[(d + 2)...]), head.count + tail.count <= 7 else { return nil }
            for (i, v) in head.enumerated() { result[i] = v }
            for (i, v) in tail.enumerated() { result[8 - tail.count + i] = v }
        } else {
            guard let g = groups(u[...]), g.count == 8 else { return nil }
            result = g
        }
        return result
    }

    /// RFC 5952 text of eight groups: lowercase, no leading zeros, the longest run of two or more zero groups (first on a tie) as `::`.
    public static func canonicalV6(_ g: [Int]) -> String {
        var bestStart = -1, bestLen = 0
        var i = 0
        while i < 8 {
            if g[i] == 0 {
                var j = i
                while j < 8 && g[j] == 0 { j += 1 }
                if j - i > bestLen {
                    bestStart = i
                    bestLen = j - i
                }
                i = j
            } else {
                i += 1
            }
        }
        func hex(_ v: Int) -> String { String(v, radix: 16) }
        if bestLen < 2 { return g.map(hex).joined(separator: ":") }
        let head = g[0..<bestStart].map(hex).joined(separator: ":")
        let tail = g[(bestStart + bestLen)...].map(hex).joined(separator: ":")
        return head + "::" + tail
    }

    /// trust.md 6.6, address part only: RFC 1918, link-local, fc00::/7, fe80::/10 and the overlay range 100.64.0.0/10. Never public, wildcard or loopback.
    public static func eligible(_ e: QrEndpoint, policy: AddressPolicy) -> Bool {
        if !e.ipv6 {
            guard let o = ipv4Octets(e.addr) else { return false }
            if o[0] == 127 { return policy.allowsLoopback }
            return o[0] == 10 || (o[0] == 172 && (16...31).contains(o[1])) || (o[0] == 192 && o[1] == 168) || (o[0] == 169 && o[1] == 254) || (o[0] == 100 && (64...127).contains(o[1]))
        }
        guard let g = ipv6Groups(e.addr) else { return false }
        if g.allSatisfy({ $0 == 0 }) { return false }
        if g[0..<7].allSatisfy({ $0 == 0 }) && g[7] == 1 { return policy.allowsLoopback }
        return (g[0] & 0xFE00) == 0xFC00 || (g[0] & 0xFFC0) == 0xFE80
    }
}

/// Destination eligibility (trust 6.6 / R41-T-06). Applied to every endpoint source before the DIAL intent row, together with the registry's outbound
/// authorisation (the caller's check). 100.64.0.0/10 only through the user-selected overlay interface.
public enum DestinationEligibility {
    public static func check(addr: String, port: Int, source: EndpointSource, overlaySelected: Bool = false, policy: AddressPolicy = .mesh) -> Destination {
        _ = source  // every source is judged the same way; the parameter keeps call sites explicit
        if !(1...65535).contains(port) { return .refused("BAD_PORT") }
        if addr.contains("%") { return .refused("ZONE_ID") }
        let text = addr.lowercased()
        let ipv6 = text.contains(":")
        let e = QrEndpoint(addr: text, port: port, ipv6: ipv6)
        if ipv6 {
            guard let g = Endpoints.ipv6Groups(text) else { return .refused("NOT_AN_IP_LITERAL") }
            if g.allSatisfy({ $0 == 0 }) { return .refused("WILDCARD") }
            if (g[0] & 0xFF00) == 0xFF00 { return .refused("MULTICAST") }
            if g[0..<5].allSatisfy({ $0 == 0 }) && g[5] == 0xFFFF { return .refused("IPV4_MAPPED") }
        } else {
            guard let o = Endpoints.ipv4Octets(text) else { return .refused("NOT_AN_IP_LITERAL") }
            if o.allSatisfy({ $0 == 0 }) { return .refused("WILDCARD") }
            if (224...239).contains(o[0]) { return .refused("MULTICAST") }
            if o[0] == 255 { return .refused("BROADCAST") }
            if o[0] == 100 && (64...127).contains(o[1]) && !overlaySelected { return .refused("OVERLAY_NOT_SELECTED") }
        }
        return Endpoints.eligible(e, policy: policy) ? .eligible : .refused("NOT_PRIVATE")
    }
}

/// A connection to an address that belongs to THIS host (for example the runner's own en0 address, dialled by a simulator app that shares the host's network)
/// is routed by the OS over lo0, so Network.framework reports `.loopback` for it although the address is an ordinary private one. This decides, purely, whether
/// such a loopback path may be read as a LAN path. Fail-closed: the destination must pass `DestinationEligibility` under `policy` with no overlay selected
/// (so 127/8, ::1, wildcard, public and 100.64/10 are all refused here, whatever `ownInterfaceAddresses` holds), and must be one of the addresses the caller
/// found on this host's own non-loopback interfaces.
public enum SameHostRouting {
    public static func loopbackPathIsLan(addr: String, port: Int, policy: AddressPolicy, ownInterfaceAddresses: Set<String>) -> Bool {
        guard DestinationEligibility.check(addr: addr, port: port, source: .user, overlaySelected: false, policy: policy) == .eligible else { return false }
        let text = addr.lowercased()
        let canonical = text.contains(":") ? (Endpoints.parse("[\(text)]:\(port)")?.addr ?? text) : text
        return ownInterfaceAddresses.contains(canonical)
    }
}
