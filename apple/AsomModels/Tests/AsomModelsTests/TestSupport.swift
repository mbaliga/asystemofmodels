import Foundation
@testable import AsomModels

enum TestPaths {
    /// <repo>/apple/AsomModels/Tests/AsomModelsTests/TestSupport.swift -> <repo>
    static var repoRoot: URL {
        var u = URL(fileURLWithPath: #filePath)
        for _ in 0..<5 { u.deleteLastPathComponent() }
        return u
    }

    static var resources: URL {
        URL(fileURLWithPath: #filePath).deletingLastPathComponent().appendingPathComponent("Resources", isDirectory: true)
    }

    static func fixture(_ relative: String) throws -> Data {
        let fileUrl = repoRoot.appendingPathComponent(relative)
        return try Data(contentsOf: fileUrl)
    }
}

enum TestEntries {
    /// A ModelEntry for the downloader tests, built from JSON so the real decoder is exercised.
    static func entry(id: String = "m1", url: String, sha256: String, bytes: Int, hosts: [String], format: String = "gguf") throws -> ModelEntry {
        let hostList = hosts.map { "\"\($0)\"" }.joined(separator: ",")
        let json = """
        {"id":"\(id)","family":"f","kind":"chat","files":[{"url":"\(url)","sha256":"\(sha256)","bytes":\(bytes),
        "revision":"\(String(repeating: "a", count: 40))","format":"\(format)","hosts":[\(hostList)]}]}
        """
        return try JSONDecoder().decode(ModelEntry.self, from: Data(json.utf8))
    }

    static func sha256Hex(_ data: Data) throws -> String {
        let tmp = FileManager.default.temporaryDirectory.appendingPathComponent("sha-\(UUID().uuidString)")
        try data.write(to: tmp)
        defer { try? FileManager.default.removeItem(at: tmp) }
        return try FileHashing.sha256Hex(of: tmp)
    }
}

/// A thread-safe append-only list for test observations.
final class Box<T>: @unchecked Sendable {
    private let lock = NSLock()
    private var items: [T] = []
    func append(_ x: T) {
        lock.lock()
        items.append(x)
        lock.unlock()
    }
    var all: [T] {
        lock.lock()
        defer { lock.unlock() }
        return items
    }
}

final class Counter: @unchecked Sendable {
    private let lock = NSLock()
    private var n = 0
    func add(_ k: Int) {
        lock.lock()
        n += k
        lock.unlock()
    }
    var value: Int {
        lock.lock()
        defer { lock.unlock() }
        return n
    }
}
