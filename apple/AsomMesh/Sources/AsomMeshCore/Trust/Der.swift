// A small deterministic DER writer for the two fixed certificate templates of trust.md 2.4 (so the same inputs always give the same bytes and an
// external signer, the Secure Enclave, can sign the TBS), and a strict reader on swift-asn1's DER parser.
// The reader adds what the template profile needs on top of swift-asn1's structural checks: single-byte tags, a length of at most 3 octets, an element of at
// most 1 MiB, DER-only BOOLEANs, minimal INTEGERs, and the RFC 5280 time forms.
import SwiftASN1

public struct DerError: Error, Sendable, Equatable {
    public let why: String
    public init(_ why: String) { self.why = why }
}

public enum Der {
    public static let sequence: UInt8 = 0x30, set: UInt8 = 0x31, integer: UInt8 = 0x02, bitString: UInt8 = 0x03, octetString: UInt8 = 0x04
    public static let oid: UInt8 = 0x06, utf8String: UInt8 = 0x0C, utcTime: UInt8 = 0x17, generalizedTime: UInt8 = 0x18, boolean: UInt8 = 0x01

    static func length(_ n: Int) -> [UInt8] {
        precondition(n >= 0)
        if n < 0x80 { return [UInt8(n)] }
        if n < 0x100 { return [0x81, UInt8(n)] }
        if n < 0x10000 { return [0x82, UInt8(n >> 8), UInt8(n & 0xFF)] }
        preconditionFailure("a certificate field of \(n) bytes is not expected")
    }

    public static func tlv(_ tag: UInt8, _ body: [UInt8]) -> [UInt8] { [tag] + length(body.count) + body }
    public static func seq(_ parts: [UInt8]...) -> [UInt8] { tlv(sequence, Array(parts.joined())) }
    public static func setOf(_ parts: [UInt8]...) -> [UInt8] { tlv(set, Array(parts.joined())) }
    /// A context-specific constructed tag `[n]` (explicit tagging).
    public static func explicit(_ n: UInt8, _ body: [UInt8]) -> [UInt8] { tlv(0xA0 | n, body) }
    /// A context-specific primitive tag `[n]` (implicit tagging of an OCTET STRING).
    public static func implicitPrimitive(_ n: UInt8, _ body: [UInt8]) -> [UInt8] { tlv(0x80 | n, body) }

    /// An OBJECT IDENTIFIER from its dotted form (arcs below 2^28, which every OID here is).
    public static func oidValue(_ dotted: String) -> [UInt8] {
        let arcs = dotted.split(separator: ".").map { UInt64($0)! }
        precondition(arcs.count >= 2)
        var body: [UInt8] = []
        func base128(_ v: UInt64) {
            var groups: [UInt8] = []
            var x = v
        repeat {
                groups.append(UInt8(x & 0x7F))
                x >>= 7
            } while x > 0
            for i in stride(from: groups.count - 1, through: 0, by: -1) { body.append(i == 0 ? groups[i] : groups[i] | 0x80) }
        }
        base128(arcs[0] * 40 + arcs[1])
        for a in arcs.dropFirst(2) { base128(a) }
        return tlv(oid, body)
    }

    /// A positive INTEGER from unsigned big-endian bytes: leading zero bytes are dropped, one is added if the high bit is set.
    public static func integerUnsigned(_ bytes: [UInt8]) -> [UInt8] {
        var k = 0
        while k < bytes.count - 1 && bytes[k] == 0 { k += 1 }
        var body = Array(bytes[k...])
        if body.isEmpty { body = [0] }
        if body[0] & 0x80 != 0 { body = [0] + body }
        return tlv(integer, body)
    }

    public static func integerValue(_ v: Int) -> [UInt8] {
        precondition(v >= 0 && v < 0x7FFF_FFFF)
        var b: [UInt8] = []
        var x = v
        repeat {
            b.insert(UInt8(x & 0xFF), at: 0)
            x >>= 8
        } while x > 0
        if b[0] & 0x80 != 0 { b.insert(0, at: 0) }
        return tlv(integer, b)
    }

    public static func bitStringValue(_ bytes: [UInt8], unusedBits: Int = 0) -> [UInt8] { tlv(bitString, [UInt8(unusedBits)] + bytes) }
    public static func octetStringValue(_ bytes: [UInt8]) -> [UInt8] { tlv(octetString, bytes) }
    public static func utf8Value(_ s: String) -> [UInt8] { tlv(utf8String, Array(s.utf8)) }
    public static func booleanValue(_ v: Bool) -> [UInt8] { tlv(boolean, [v ? 0xFF : 0]) }

    // Civil calendar arithmetic (proleptic Gregorian, UTC), Foundation-free.
    static func civil(fromEpoch t: Int64) -> (y: Int, mo: Int, d: Int, h: Int, mi: Int, s: Int) {
        let days = Int(floorDiv(t, 86400))
        let secs = Int(t - Int64(days) * 86400)
        let z = days + 719468
        let era = (z >= 0 ? z : z - 146096) / 146097
        let doe = z - era * 146097
        let yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
        let y = yoe + era * 400
        let doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
        let mp = (5 * doy + 2) / 153
        let d = doy - (153 * mp + 2) / 5 + 1
        let m = mp < 10 ? mp + 3 : mp - 9
        return (m <= 2 ? y + 1 : y, m, d, secs / 3600, (secs % 3600) / 60, secs % 60)
    }

    static func epoch(y: Int, mo: Int, d: Int, h: Int, mi: Int, s: Int) -> Int64 {
        let yy = mo <= 2 ? y - 1 : y
        let era = (yy >= 0 ? yy : yy - 399) / 400
        let yoe = yy - era * 400
        let doy = (153 * (mo > 2 ? mo - 3 : mo + 9) + 2) / 5 + d - 1
        let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        let days = era * 146097 + doe - 719468
        return Int64(days) * 86400 + Int64(h * 3600 + mi * 60 + s)
    }

    private static func floorDiv(_ a: Int64, _ b: Int64) -> Int64 { a >= 0 ? a / b : -((-a + b - 1) / b) }

    private static func pad(_ v: Int, _ w: Int) -> String {
        let s = String(v)
        return String(repeating: "0", count: max(0, w - s.count)) + s
    }

    /// RFC 5280 4.1.2.5: UTCTime up to and including 2049, GeneralizedTime from 2050. Whole seconds, always `Z`.
    public static func time(_ epochSec: Int64) -> [UInt8] {
        let c = civil(fromEpoch: epochSec)
        if (1950...2049).contains(c.y) { return tlv(utcTime, Array("\(pad(c.y % 100, 2))\(pad(c.mo, 2))\(pad(c.d, 2))\(pad(c.h, 2))\(pad(c.mi, 2))\(pad(c.s, 2))Z".utf8)) }
        return generalizedTimeValue(epochSec)
    }

    public static func generalizedTimeValue(_ epochSec: Int64) -> [UInt8] {
        let c = civil(fromEpoch: epochSec)
        return tlv(generalizedTime, Array("\(pad(c.y, 4))\(pad(c.mo, 2))\(pad(c.d, 2))\(pad(c.h, 2))\(pad(c.mi, 2))\(pad(c.s, 2))Z".utf8))
    }
}

/// One element of a DER document.
public struct Tlv: Sendable {
    public let tag: UInt8
    public let whole: [UInt8]
    public let content: [UInt8]
    let node: ASN1Node
}

public enum DerReader {
    private static let maxLen = 1 << 20

    private static func wrap(_ node: ASN1Node) throws -> Tlv {
        let whole = Array(node.encodedBytes)
        guard let tag = whole.first else { throw DerError("empty element") }
        if tag & 0x1F == 0x1F { throw DerError("multi-byte tags are not used") }
        guard whole.count >= 2 else { throw DerError("missing length") }
        let first = Int(whole[1])
        var headerLen = 2
        if first >= 0x80 {
            let n = first & 0x7F
            if n == 0 { throw DerError("indefinite length") }
            if n > 3 { throw DerError("length of \(n) octets") }
            headerLen += n
        }
        guard headerLen <= whole.count else { throw DerError("truncated length") }
        if whole.count - headerLen > maxLen { throw DerError("element overruns its container") }
        return Tlv(tag: tag, whole: whole, content: Array(whole[headerLen...]), node: node)
    }

    /// One element that must span the whole input.
    public static func single(_ bytes: [UInt8]) throws -> Tlv {
        do { return try wrap(try DER.parse(bytes)) } catch let e as DerError { throw e } catch { throw DerError("not DER: \(error)") }
    }

    /// The children of a constructed element.
    public static func children(_ t: Tlv) throws -> [Tlv] {
        guard case let .constructed(coll) = t.node.content else { throw DerError("element is primitive where children were expected") }
        return try coll.map { try wrap($0) }
    }

    public static func expect(_ t: Tlv, _ tag: UInt8, _ what: String) throws -> Tlv {
        if t.tag != tag { throw DerError("\(what): unexpected tag") }
        return t
    }

    /// Dotted form of an OID element.
    public static func oidString(_ t: Tlv) throws -> String {
        _ = try expect(t, Der.oid, "OBJECT IDENTIFIER")
        if t.content.isEmpty { throw DerError("empty OID") }
        var arcs: [UInt64] = []
        var v: UInt64 = 0
        var fresh = true
        for b in t.content {
            if fresh && b == 0x80 { throw DerError("non-minimal OID arc") }
            fresh = false
            if v > (UInt64.max >> 8) { throw DerError("OID arc too large") }
            v = (v << 7) | UInt64(b & 0x7F)
            if b & 0x80 == 0 {
                arcs.append(v)
                v = 0
                fresh = true
            }
        }
        if !fresh { throw DerError("truncated OID") }
        let f = arcs[0]
        let head: [String] = f < 40 ? ["0", String(f)] : (f < 80 ? ["1", String(f - 40)] : ["2", String(f - 80)])
        return (head + arcs.dropFirst().map { String($0) }).joined(separator: ".")
    }

    /// BOOLEAN with the DER values only (`00` or `ff`).
    public static func boolean(_ t: Tlv) throws -> Bool {
        _ = try expect(t, Der.boolean, "BOOLEAN")
        if t.content.count != 1 { throw DerError("BOOLEAN length") }
        switch t.content[0] {
        case 0: return false
        case 0xFF: return true
        default: throw DerError("BOOLEAN is not 00 or ff")
        }
    }

    /// A non-negative INTEGER that fits an Int64, in minimal form.
    public static func smallInteger(_ t: Tlv) throws -> Int64 {
        _ = try expect(t, Der.integer, "INTEGER")
        let c = t.content
        if c.isEmpty || c.count > 8 { throw DerError("INTEGER length") }
        if c[0] & 0x80 != 0 { throw DerError("negative INTEGER") }
        if c.count > 1 && c[0] == 0 && c[1] & 0x80 == 0 { throw DerError("non-minimal INTEGER") }
        var v: UInt64 = 0
        for b in c { v = (v << 8) | UInt64(b) }
        if v > UInt64(Int64.max) { throw DerError("INTEGER too large") }
        return Int64(v)
    }

    /// `YYMMDDHHMMSSZ` (UTCTime, 1950..2049) or `YYYYMMDDHHMMSSZ` (GeneralizedTime, 2050 and later): the RFC 5280 forms only.
    public static func time(_ t: Tlv) throws -> Int64 {
        let s = Array(t.content)
        let digits: [UInt8]
        let year: Int
        func num(_ a: ArraySlice<UInt8>) -> Int? { a.allSatisfy { $0 >= 0x30 && $0 <= 0x39 } ? a.reduce(0) { $0 * 10 + Int($1 - 0x30) } : nil }
        if t.tag == Der.utcTime {
            guard s.count == 13, s.last == 0x5A else { throw DerError("UTCTime form") }
            guard let yy = num(s[0..<2]) else { throw DerError("UTCTime digits") }
            digits = Array(s[0..<12])
            year = yy >= 50 ? 1900 + yy : 2000 + yy
        } else if t.tag == Der.generalizedTime {
            guard s.count == 15, s.last == 0x5A else { throw DerError("GeneralizedTime form") }
            guard let yyyy = num(s[0..<4]) else { throw DerError("GeneralizedTime digits") }
            if yyyy < 2050 { throw DerError("GeneralizedTime before 2050 (RFC 5280 requires UTCTime)") }
            digits = Array(s[0..<14])
            year = yyyy
        } else {
            throw DerError("not a time")
        }
        guard digits.allSatisfy({ $0 >= 0x30 && $0 <= 0x39 }) else { throw DerError("time digits") }
        let rest = Array(digits[(digits.count - 10)...])
        let mo = num(rest[0..<2])!, d = num(rest[2..<4])!, h = num(rest[4..<6])!, mi = num(rest[6..<8])!, sec = num(rest[8..<10])!
        guard (1...12).contains(mo), (1...31).contains(d), h <= 23, mi <= 59, sec <= 59 else { throw DerError("time field out of range") }
        let e = Der.epoch(y: year, mo: mo, d: d, h: h, mi: mi, s: sec)
        let back = Der.civil(fromEpoch: e)
        if back.d != d || back.mo != mo { throw DerError("no such date") }
        return e
    }
}
