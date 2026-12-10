// The exact shape of every identifier and free-text field of LAB_SPEC 7.2, and the IP-literal syntax checks (no resolver is ever called).

func bad(_ reason: String) -> WireRefusal { WireRefusal(.protocolError, reason) }

public enum Rules {
    public static let nameMaxCodePoints = 32
    public static let maxEndpoints = 4
    public static let maxSafeInt: Int64 = 9_007_199_254_740_991

    private static func b64Url(_ text: String, bytes: Int) -> Bool {
        Base64Strict.decodeURLNoPad(text)?.count == bytes
    }

    private static func isAlnum(_ c: UInt8) -> Bool { (0x30...0x39).contains(c) || (0x41...0x5A).contains(c) || (0x61...0x7A).contains(c) }

    /// 43 characters: base64url, unpadded, of 32 bytes with zero unused bits.
    public static func isNodeId(_ s: String) -> Bool { s.utf8.count == 43 && b64Url(s, bytes: 32) }
    /// 22 characters: 16 bytes.
    public static func isAttemptId(_ s: String) -> Bool { s.utf8.count == 22 && b64Url(s, bytes: 16) }
    public static func isSessionNonce(_ s: String) -> Bool { s.utf8.count == 22 && b64Url(s, bytes: 16) }
    public static func isChallenge(_ s: String) -> Bool { s.utf8.count == 43 && b64Url(s, bytes: 32) }

    /// `^[A-Za-z0-9._:-]{1,128}$`
    public static func isModelId(_ s: String) -> Bool {
        let u = Array(s.utf8)
        guard (1...128).contains(u.count) else { return false }
        return u.allSatisfy { isAlnum($0) || $0 == 0x2E || $0 == 0x5F || $0 == 0x3A || $0 == 0x2D }
    }

    /// `^[0-9a-f]{64}$`
    public static func isSha256Hex(_ s: String) -> Bool {
        let u = Array(s.utf8)
        return u.count == 64 && u.allSatisfy { (0x30...0x39).contains($0) || (0x61...0x66).contains($0) }
    }

    /// `^[A-Za-z0-9._-]{1,32}/[A-Za-z0-9._+-]{1,32}$`
    public static func isSoftware(_ s: String) -> Bool {
        let parts = Array(s.utf8).split(separator: 0x2F, omittingEmptySubsequences: false)
        guard parts.count == 2 else { return false }
        let a = parts[0], b = parts[1]
        guard (1...32).contains(a.count), (1...32).contains(b.count) else { return false }
        return a.allSatisfy { isAlnum($0) || $0 == 0x2E || $0 == 0x5F || $0 == 0x2D } && b.allSatisfy { isAlnum($0) || $0 == 0x2E || $0 == 0x5F || $0 == 0x2B || $0 == 0x2D }
    }

    /// A device name: 1 to 32 code points and no control character.
    public static func isName(_ s: String) -> Bool {
        let scalars = Array(s.unicodeScalars)
        guard (1...nameMaxCodePoints).contains(scalars.count) else { return false }
        return !scalars.contains { $0.value < 0x20 || (0x7F...0x9F).contains($0.value) }
    }

    public static func isCount(_ v: Int64) -> Bool { v >= 0 && v <= maxSafeInt }
}

/// IP literals only: no DNS name, no zone identifier, no brackets.
public enum IpLiteral {
    public static func isValid(_ s: String) -> Bool { isV4(s) || isV6(s) }

    public static func isV4(_ s: String) -> Bool {
        let parts = s.split(separator: ".", omittingEmptySubsequences: false)
        guard parts.count == 4 else { return false }
        return parts.allSatisfy { p in
            let u = Array(p.utf8)
            guard (1...3).contains(u.count), u.allSatisfy({ (0x30...0x39).contains($0) }), u.count == 1 || u[0] != 0x30 else { return false }
            return Int(p)! <= 255
        }
    }

    private static func isHexGroup(_ g: Substring) -> Bool {
        (1...4).contains(g.utf8.count) && g.utf8.allSatisfy { (0x30...0x39).contains($0) || (0x61...0x66).contains($0) || (0x41...0x46).contains($0) }
    }

    public static func isV6(_ s: String) -> Bool {
        if s.isEmpty { return false }
        if s.utf8.contains(where: { !((0x30...0x39).contains($0) || (0x61...0x66).contains($0) || (0x41...0x46).contains($0) || $0 == 0x3A || $0 == 0x2E) }) { return false }
        let doubleRanges = s.ranges(of: "::")
        var dbl: String.Index?
        if let first = doubleRanges.first {
            dbl = first.lowerBound
            // a second "::" anywhere after the first one's start (overlapping ":::" included) is refused
            if s.range(of: "::", range: s.index(after: first.lowerBound)..<s.endIndex) != nil { return false }
        }
        var groups: [Substring]
        var v4Allowed: Bool
        if let d = dbl {
            let left = s[s.startIndex..<d]
            let right = s[s.index(d, offsetBy: 2)...]
            let l = left.isEmpty ? [] : left.split(separator: ":", omittingEmptySubsequences: false)
            let r = right.isEmpty ? [] : right.split(separator: ":", omittingEmptySubsequences: false)
            groups = l + r
            v4Allowed = !r.isEmpty
        } else {
            groups = s.split(separator: ":", omittingEmptySubsequences: false)
            v4Allowed = true
        }
        if groups.contains(where: { $0.isEmpty }) { return false }
        var width = 0
        for (k, g) in groups.enumerated() {
            let last = k == groups.count - 1
            if g.contains(".") {
                if !(last && v4Allowed && isV4(String(g))) { return false }
                width += 2
            } else {
                if !isHexGroup(g) { return false }
                width += 1
            }
        }
        return dbl != nil ? width <= 7 : width == 8
    }
}

extension String {
    /// Non-overlapping ranges of `needle` (Foundation-free).
    func ranges(of needle: String) -> [Range<String.Index>] {
        var out: [Range<String.Index>] = []
        var from = startIndex
        while let r = range(of: needle, range: from..<endIndex) {
            out.append(r)
            from = r.upperBound
        }
        return out
    }

    func range(of needle: String, range limit: Range<String.Index>) -> Range<String.Index>? {
        let n = Array(needle.utf8)
        guard !n.isEmpty else { return nil }
        var i = limit.lowerBound
        while i < limit.upperBound {
            var j = i
            var k = 0
            while k < n.count, j < limit.upperBound, utf8[j] == n[k] {
                j = utf8.index(after: j)
                k += 1
            }
            if k == n.count { return i..<j }
            i = utf8.index(after: i)
        }
        return nil
    }

    func range(of needle: String) -> Range<String.Index>? { range(of: needle, range: startIndex..<endIndex) }
}
