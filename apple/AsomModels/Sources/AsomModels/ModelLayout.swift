import Foundation

/// On-disk names, the same as the Kotlin ModelLayout: <root>/<id>/weights.gguf(.part) + verified.json.
public struct ModelLayout: Sendable {
    public let root: URL

    public init(root: URL) { self.root = root }

    public func dir(_ modelId: String) -> URL { root.appendingPathComponent(modelId, isDirectory: true) }
    public func weights(_ modelId: String) -> URL { dir(modelId).appendingPathComponent("weights.gguf") }
    public func part(_ modelId: String) -> URL { dir(modelId).appendingPathComponent("weights.gguf.part") }
    public func verified(_ modelId: String) -> URL { dir(modelId).appendingPathComponent("verified.json") }

    /// Application Support/asom/models, excluded from backups (a model is re-downloadable).
    public static func defaultRoot() -> URL {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory
        return base.appendingPathComponent("asom", isDirectory: true).appendingPathComponent("models", isDirectory: true)
    }
}

/// `verified.json`, written next to weights.gguf after a successful, hash-verified download or import.
/// Same JSON as the Kotlin VerifiedRecord: modelId, sha256, bytes, revision (omitted when null), verifiedAt.
public struct VerifiedRecord: Sendable, Equatable {
    public let modelId: String
    public let sha256: String
    public let bytes: Int64
    public let revision: String?
    public let verifiedAt: String

    public init(modelId: String, sha256: String, bytes: Int64, revision: String?, verifiedAt: String) {
        self.modelId = modelId
        self.sha256 = sha256
        self.bytes = bytes
        self.revision = revision
        self.verifiedAt = verifiedAt
    }

    public func jsonString() -> String {
        var s = "{\"modelId\":\(JSONText.quote(modelId)),\"sha256\":\(JSONText.quote(sha256)),\"bytes\":\(bytes)"
        if let revision = revision { s += ",\"revision\":\(JSONText.quote(revision))" }
        s += ",\"verifiedAt\":\(JSONText.quote(verifiedAt))}"
        return s
    }

    public static func decode(_ data: Data) -> VerifiedRecord? {
        guard let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
              let modelId = obj["modelId"] as? String, let sha = obj["sha256"] as? String,
              let bytes = (obj["bytes"] as? NSNumber)?.int64Value, let at = obj["verifiedAt"] as? String
        else { return nil }
        return VerifiedRecord(modelId: modelId, sha256: sha, bytes: bytes, revision: obj["revision"] as? String, verifiedAt: at)
    }

    static func iso8601(_ epochMs: Int64) -> String {
        let f = ISO8601DateFormatter()
        f.formatOptions = [.withInternetDateTime]
        return f.string(from: Date(timeIntervalSince1970: Double(epochMs) / 1000.0))
    }
}

enum JSONText {
    /// A JSON string literal with the escapes JSON requires.
    static func quote(_ s: String) -> String {
        var out = "\""
        for u in s.unicodeScalars {
            switch u {
            case "\"": out += "\\\""
            case "\\": out += "\\\\"
            case "\n": out += "\\n"
            case "\r": out += "\\r"
            case "\t": out += "\\t"
            default:
                if u.value < 0x20 {
                    let h = String(u.value, radix: 16)
                    out += "\\u" + String(repeating: "0", count: 4 - h.count) + h
                } else {
                    out.unicodeScalars.append(u)
                }
            }
        }
        return out + "\""
    }
}

public enum StorageProbe {
    /// Bytes available for a download into `url`'s volume (walks up to the nearest existing ancestor).
    /// Apple: volumeAvailableCapacityForImportantUsage; Linux: the file-system free size.
    public static func freeBytes(at url: URL) -> Int64 {
        var probe = url
        while !FileManager.default.fileExists(atPath: probe.path), probe.pathComponents.count > 1 {
            probe = probe.deletingLastPathComponent()
        }
        // watchOS has no "important usage" capacity key: it falls through to the file-system free size below
        #if canImport(Darwin) && !os(watchOS)
        if let values = try? probe.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey]),
           let cap = values.volumeAvailableCapacityForImportantUsage {
            return cap
        }
        #endif
        if let attrs = try? FileManager.default.attributesOfFileSystem(forPath: probe.path),
           let free = attrs[.systemFreeSize] as? NSNumber {
            return free.int64Value
        }
        return 0
    }
}

/// Installed-model bookkeeping over a ModelLayout.
public struct ModelStore: Sendable {
    public let layout: ModelLayout

    public init(layout: ModelLayout) { self.layout = layout }

    /// Verified means weights.gguf and verified.json both exist and the record's sha256 matches the catalogue file.
    public func isVerified(_ entry: ModelEntry) -> Bool {
        let recordUrl = layout.verified(entry.id)
        guard let file = entry.files.first,
              let data = try? Data(contentsOf: recordUrl),
              let rec = VerifiedRecord.decode(data) else { return false }
        return FileManager.default.fileExists(atPath: layout.weights(entry.id).path)
            && rec.sha256.lowercased() == file.sha256.lowercased() && rec.bytes == file.bytes
    }

    /// Bytes of a partial download (0 when none).
    public func partialBytes(_ modelId: String) -> Int64 {
        let attrs = try? FileManager.default.attributesOfItem(atPath: layout.part(modelId).path)
        return (attrs?[.size] as? NSNumber)?.int64Value ?? 0
    }

    /// Deletes the model directory (weights, part, verified.json).
    public func evict(_ modelId: String) throws {
        let dir = layout.dir(modelId)
        if FileManager.default.fileExists(atPath: dir.path) {
            try FileManager.default.removeItem(at: dir)
        }
    }
}
