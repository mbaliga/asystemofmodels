// T15 and T16 (design 5, trust critiques): peer-supplied strings never flow into headers, rows or UI unvalidated, and a request body forwarded to a peer
// passes an allow-list first.
import Foundation

public enum PeerText {
    /// T15: a peer's self-reported name for display. NFC-normalised, control and bidirectional-control characters removed, at most 32 code points, and
    /// always followed by the label that says whose word it is.
    public static func displayName(_ raw: String) -> String {
        let nfc = raw.precomposedStringWithCanonicalMapping
        var out = String.UnicodeScalarView()
        for sc in nfc.unicodeScalars {
            let v = sc.value
            if v < 0x20 || (0x7F...0x9F).contains(v) || v == 0x2028 || v == 0x2029 || (0x202A...0x202E).contains(v) || (0x2066...0x2069).contains(v)
                || v == 0x200E || v == 0x200F || v == 0x061C || v == 0xFFFD { continue }
            out.append(sc)
            if out.count == Rules.nameMaxCodePoints { break }
        }
        return String(out) + " (self-reported)"
    }

    /// T15: `servedModel` must byte-equal the model id in the requester's own offer; otherwise the attempt ends as PROTOCOL_ERROR. The header's model is
    /// always the requester's offered id, so a peer can never put its own text in `X-Asom-Served-By`.
    public static func servedModelMatches(offered: String, claimed: String) -> Bool { Array(offered.utf8) == Array(claimed.utf8) && Rules.isModelId(offered) }

    /// T15: `usage` is clamped to [0, maxTokens]; the second value says the claim exceeded the bound.
    public static func clampUsage(_ claimed: Int64, maxTokens: Int64) -> (value: Int64, exceeded: Bool) {
        if claimed < 0 { return (0, true) }
        if claimed > maxTokens { return (maxTokens, true) }
        return (claimed, false)
    }
}

public enum BodyNormaliserResult: Sendable, Equatable {
    case ok(body: [UInt8], droppedFields: [String])
    /// The peer is not a candidate: the body uses a capability its engine does not declare (`response_format`, `tools`).
    case peerNotACandidate(missing: [String])
    /// The body is not one JSON object, or names a member twice.
    case malformed(String)
}

/// T16: the peer-body normaliser (requester side; SIGN-OFF as D11). Forwards an allow-list only: `model` (rewritten to the offered concrete id), `messages`, `stream`,
/// `max_tokens`, `max_completion_tokens`, `temperature`, `top_p`, `stop`, `seed`, and `response_format` / `tools` only if the peer's engine declares support (otherwise that
/// peer is not a candidate). Drops `user`, `metadata`, `safety_identifier`, `prompt_cache_key`, `store` and anything unknown, and returns the dropped field NAMES for the
/// attempt row. Values pass through byte for byte (numbers such as 0.7 are never re-rendered).
/// Claim, as restated: "asom adds no app identity to peer traffic; the prompt text itself may still identify the app or user".
public enum PeerBodyNormaliser {
    public static let allowed: Set<String> = ["model", "messages", "stream", "max_tokens", "max_completion_tokens", "temperature", "top_p", "stop", "seed"]
    public static let capabilityGated: Set<String> = ["response_format", "tools"]

    public static func normalise(body: [UInt8], offeredModel: String, peerSupports: Set<String>) -> BodyNormaliserResult {
        guard Rules.isModelId(offeredModel) else { return .malformed("the offered model id is not a valid id") }
        guard let members = scanObject(body) else { return .malformed("the body is not a JSON object") }
        var seen = Set<String>()
        for m in members { if !seen.insert(m.name).inserted { return .malformed("a member is named twice") } }
        var missing: [String] = []
        var kept: [(String, [UInt8])] = []
        var dropped: [String] = []
        for m in members {
            if m.name == "model" {
                kept.append((m.name, Array("\"\(offeredModel)\"".utf8)))
            } else if allowed.contains(m.name) {
                kept.append((m.name, m.raw))
            } else if capabilityGated.contains(m.name) {
                if peerSupports.contains(m.name) { kept.append((m.name, m.raw)) } else { missing.append(m.name) }
            } else {
                dropped.append(m.name)
            }
        }
        if !missing.isEmpty { return .peerNotACandidate(missing: missing) }
        if !kept.contains(where: { $0.0 == "model" }) { kept.insert(("model", Array("\"\(offeredModel)\"".utf8)), at: 0) }
        var out: [UInt8] = [0x7B]
        for (i, k) in kept.enumerated() {
            if i > 0 { out.append(0x2C) }
            out += jsonString(k.0)
            out.append(0x3A)
            out += k.1
        }
        out.append(0x7D)
        return .ok(body: out, droppedFields: dropped)
    }

    private static func jsonString(_ s: String) -> [UInt8] {
        var out: [UInt8] = [0x22]
        for b in s.utf8 {
            if b == 0x22 || b == 0x5C { out.append(0x5C) }
            out.append(b)
        }
        out.append(0x22)
        return out
    }

    struct Member { let name: String; let raw: [UInt8] }

    /// A structural scan of one JSON object: member names (decoded) and the raw bytes of each value. Validates nesting, strings and escapes only; it does not
    /// interpret numbers or literals (they pass through), and it refuses trailing data and anything deeper than 64 levels.
    static func scanObject(_ b: [UInt8]) -> [Member]? {
        var i = 0
        func ws() { while i < b.count, b[i] == 0x20 || b[i] == 0x09 || b[i] == 0x0A || b[i] == 0x0D { i += 1 } }
        func string() -> [UInt8]? {
            guard i < b.count, b[i] == 0x22 else { return nil }
            let start = i
            i += 1
            while i < b.count {
                let c = b[i]
                if c == 0x22 { i += 1; return Array(b[start..<i]) }
                if c < 0x20 { return nil }
                if c == 0x5C {
                    i += 1
                    guard i < b.count else { return nil }
                    if b[i] == 0x75 { guard i + 4 < b.count else { return nil }; i += 4 }
                }
                i += 1
            }
            return nil
        }
        func value(_ depth: Int) -> [UInt8]? {
            if depth > 64 { return nil }
            ws()
            guard i < b.count else { return nil }
            let start = i
            switch b[i] {
            case 0x22: return string()
            case 0x7B, 0x5B:
                let open = b[i], close: UInt8 = open == 0x7B ? 0x7D : 0x5D
                i += 1
                ws()
                if i < b.count, b[i] == close { i += 1; return Array(b[start..<i]) }
                while true {
                    if open == 0x7B {
                        ws()
                        guard string() != nil else { return nil }
                        ws()
                        guard i < b.count, b[i] == 0x3A else { return nil }
                        i += 1
                    }
                    guard value(depth + 1) != nil else { return nil }
                    ws()
                    guard i < b.count else { return nil }
                    if b[i] == 0x2C { i += 1; continue }
                    if b[i] == close { i += 1; return Array(b[start..<i]) }
                    return nil
                }
            default:
                while i < b.count, !(b[i] == 0x2C || b[i] == 0x7D || b[i] == 0x5D || b[i] == 0x20 || b[i] == 0x09 || b[i] == 0x0A || b[i] == 0x0D) { i += 1 }
                guard i > start else { return nil }
                let lit = Array(b[start..<i])
                if lit == Array("true".utf8) || lit == Array("false".utf8) || lit == Array("null".utf8) { return lit }
                let numeric = lit.allSatisfy { ($0 >= 0x30 && $0 <= 0x39) || $0 == 0x2D || $0 == 0x2B || $0 == 0x2E || $0 == 0x65 || $0 == 0x45 }
                return numeric && (lit[0] == 0x2D || (lit[0] >= 0x30 && lit[0] <= 0x39)) ? lit : nil
            }
        }
        ws()
        guard i < b.count, b[i] == 0x7B else { return nil }
        i += 1
        ws()
        var out: [Member] = []
        if i < b.count, b[i] == 0x7D {
            i += 1
        } else {
            while true {
                ws()
                guard let rawName = string() else { return nil }
                ws()
                guard i < b.count, b[i] == 0x3A else { return nil }
                i += 1
                guard let v = value(1) else { return nil }
                guard case let .success(nameValue) = StrictJSON.parse(rawName), let name = nameValue.stringValue else { return nil }
                out.append(Member(name: name, raw: v))
                ws()
                guard i < b.count else { return nil }
                if b[i] == 0x2C { i += 1; continue }
                if b[i] == 0x7D { i += 1; break }
                return nil
            }
        }
        ws()
        return i == b.count ? out : nil
    }
}
