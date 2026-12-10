// Loader and runner for the lab's conformance vectors (lab/conformance, confVersion 0.2.0), read in place, never copied.
// LAB, oracle: self. This lane is a second implementation written from the Kotlin lane's behaviour: agreement here is cross-lane agreement, NOT independence.
import AsomMeshCore
import Foundation

public struct Vector: Sendable {
    public let id: String
    public let status: String
    public let input: JValue
    public let expectOk: JValue?
    public let expectReject: String?
    public let expectDetail: JValue?
    public let file: String

    public func s(_ k: String) -> String? { input.member(k)?.stringValue }
    public func i(_ k: String) -> Int64? { input.member(k)?.intValue }
    public var kind: String { s("kind") ?? "" }
}

public enum Observed: Sendable {
    case ok(JValue)
    case reject(String, detail: JValue? = nil)
}

public enum Outcome: Sendable, Equatable {
    case pass
    case fail(String)
    /// The vector's kind or profile is not implemented by this lane. Never counted as a pass; listed in ci/not-implemented.txt.
    case notImplemented(String)
}

public struct NotImplemented: Error { public let why: String; public init(_ why: String) { self.why = why } }
public struct LawViolation: Error { public let message: String; public init(_ m: String) { message = m } }

public enum VectorLoader {
    /// `lab/conformance` of the repository that holds this package, found from this file's own path (`#filePath`), or ASOM_CONFORMANCE_DIR.
    public static func conformanceDir(_ here: String = #filePath) -> String {
        if let e = ProcessInfo.processInfo.environment["ASOM_CONFORMANCE_DIR"], !e.isEmpty { return e }
        // .../apple/AsomMesh/Sources/AsomMeshConformance/Vectors.swift -> repo root is five components up
        var url = URL(fileURLWithPath: here)
        for _ in 0..<5 { url.deleteLastPathComponent() }
        return url.appendingPathComponent("lab/conformance").path
    }

    public static func repoRoot(_ here: String = #filePath) -> String {
        var url = URL(fileURLWithPath: here)
        for _ in 0..<5 { url.deleteLastPathComponent() }
        return url.path
    }

    public static func load(path: String) throws -> [Vector] {
        guard let data = FileManager.default.contents(atPath: path) else { throw LawViolation("cannot read \(path)") }
        guard case let .success(doc) = StrictJSON.parse([UInt8](data)) else { throw LawViolation("\(path) is not strict JSON") }
        guard let arr = doc.member("vectors")?.elements else { throw LawViolation("\(path) has no vectors") }
        return arr.map { v in
            let expect = v.member("expect")
            let ok = expect?.member("ok")
            let rej = expect?.member("reject")?.stringValue
            return Vector(id: v.member("id")?.stringValue ?? "?", status: v.member("status")?.stringValue ?? "", input: v.member("input") ?? .null,
                          expectOk: ok, expectReject: rej, expectDetail: v.member("expectDetail"), file: path)
        }
    }
}

// MARK: JValue helpers

public func jo(_ m: [(String, JValue)]) -> JValue { .object(m.map { JMember(name: $0.0, value: $0.1) }) }
public func js(_ s: String) -> JValue { .string(s) }
public func ji(_ i: Int) -> JValue { .int(Int64(i)) }
public func jl(_ i: Int64) -> JValue { .int(i) }
public func jstrings(_ l: [String]) -> JValue { .array(l.map { .string($0) }) }

extension JValue {
    func str(_ k: String) throws -> String {
        guard let s = member(k)?.stringValue else { throw LawViolation("vector shape: \(k) is not a string") }
        return s
    }
    func int(_ k: String) throws -> Int64 {
        guard let s = member(k)?.intValue else { throw LawViolation("vector shape: \(k) is not an int") }
        return s
    }
    func bool(_ k: String) throws -> Bool {
        guard case let .bool(b)? = member(k) else { throw LawViolation("vector shape: \(k) is not a bool") }
        return b
    }
    func arr(_ k: String) throws -> [JValue] {
        guard let a = member(k)?.elements else { throw LawViolation("vector shape: \(k) is not an array") }
        return a
    }
    func strOrNil(_ k: String) -> String? { member(k)?.stringValue }
    func strings(_ k: String) throws -> [String] { try arr(k).map { guard let s = $0.stringValue else { throw LawViolation("vector shape: \(k)[] is not a string") }; return s } }
    func hex(_ k: String) throws -> [UInt8] {
        guard let h = Hashes.unhex(try str(k)) else { throw LawViolation("vector shape: \(k) is not hex") }
        return h
    }
}

/// A byte source as vectors write it: a list of `{hex}` and `{repeat, count}` parts.
func expandBytes(_ parts: [JValue]) throws -> [UInt8] {
    var out: [UInt8] = []
    for p in parts {
        if let h = p.member("hex")?.stringValue {
            guard let b = Hashes.unhex(h) else { throw LawViolation("bad hex part") }
            out += b
        } else {
            guard let unit = Hashes.unhex(try p.str("repeat")) else { throw LawViolation("bad repeat part") }
            let n = Int(try p.int("count"))
            for k in 0..<(unit.count * n) { out.append(unit[k % unit.count]) }
        }
    }
    return out
}

// MARK: families

public protocol Family {
    var name: String { get }
    /// The file(s) of the family, relative to the conformance dir (or to the repository root when it starts with `core/`).
    var files: [String] { get }
    func observe(_ v: Vector) throws -> Observed
    /// What part of the expected value this lane compares (L02: the requester's rows only). Identity by default.
    func project(_ expected: JValue) -> JValue
}

extension Family {
    public func project(_ expected: JValue) -> JValue { expected }
}

public struct FamilyResult: Sendable {
    public let family: String
    public var total = 0, pass = 0, fail = 0, notImplemented = 0
    public var failures: [String] = []
    public var lines: [String] = []
    public var notImplementedIds: [(String, String)] = []
}

public enum Runner {
    public static func families(loopback: AddressPolicy? = nil) -> [Family] { [W06(), W07(), W10(loopback: loopback), W04(loopback: loopback), W05(), L02()] }

    public static func compare(_ v: Vector, _ o: Observed, _ fam: Family? = nil) -> Outcome {
        switch o {
        case let .ok(value):
            guard let want = v.expectOk else { return .fail("expected reject \(v.expectReject ?? "?"), implementation accepted") }
            let w = fam?.project(want) ?? want
            return value == w ? .pass : .fail("expected \(describe(w)) but observed \(describe(value))")
        case let .reject(code, detail):
            guard let want = v.expectReject else { return .fail("expected ok, implementation rejected with \(code)") }
            if code != want { return .fail("expected reject \(want) but observed \(code)") }
            if let wd = v.expectDetail, detail != wd { return .fail("expected detail \(describe(wd)) but observed \(detail.map(describe) ?? "none")") }
            return .pass
        }
    }

    static func describe(_ v: JValue) -> String {
        guard let b = try? JCS.serialize(v) else { return "<unserialisable>" }
        let s = String(decoding: b, as: UTF8.self)
        return s.count > 400 ? String(s.prefix(400)) + "..." : s
    }

    public static func run(_ fam: Family, dir: String = VectorLoader.conformanceDir()) throws -> FamilyResult {
        var r = FamilyResult(family: fam.name)
        for rel in fam.files {
            let path = rel.hasPrefix("core/") ? VectorLoader.repoRoot() + "/" + rel : dir + "/" + rel
            for v in try VectorLoader.load(path: path) {
                r.total += 1
                do {
                    let o = try fam.observe(v)
                    switch compare(v, o, fam) {
                    case .pass: r.pass += 1
                    case let .fail(why): r.fail += 1; r.failures.append("\(v.id): \(why)")
                    case .notImplemented: break
                    }
                    switch o {
                    case .ok: r.lines.append("\(v.id) ok")
                    case let .reject(c, _): r.lines.append("\(v.id) reject \(c)")
                    }
                } catch let n as NotImplemented {
                    r.notImplemented += 1
                    r.notImplementedIds.append((v.id, n.why))
                } catch let l as LawViolation {
                    r.fail += 1
                    r.failures.append("\(v.id): law violation: \(l.message)")
                    r.lines.append("\(v.id) error LawViolation")
                } catch {
                    r.fail += 1
                    r.failures.append("\(v.id): \(error)")
                    r.lines.append("\(v.id) error")
                }
            }
        }
        return r
    }
}
