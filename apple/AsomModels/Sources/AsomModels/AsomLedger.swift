import Foundation

/// Egress classes, the subset the Apple app uses. Wire form is lowercase ("download", "local").
/// Decoding is case-insensitive because kotlinx.serialization writes the Kotlin enum constant name ("DOWNLOAD").
public enum Egress: String, Sendable, Equatable {
    case local, cloud, catalogue, download
}

extension Egress: Decodable {
    public init(from decoder: Decoder) throws {
        let raw = try decoder.singleValueContainer().decode(String.self)
        guard let e = Egress(rawValue: raw.lowercased()) else {
            throw DecodingError.dataCorrupted(.init(codingPath: decoder.codingPath, debugDescription: "unknown egress \(raw)"))
        }
        self = e
    }
}

/// One ledger row. Field names are those of the Kotlin RouteRecord (core/contract), the single source of truth.
public struct RouteRecord: Decodable, Sendable, Equatable {
    public let ts: Int64
    public let callerPkg: String
    public let requestedModel: String
    public let servedProvider: String?
    public let servedModel: String?
    public let egress: Egress
    public let bytesOut: Int64
    public let tokensIn: Int64?
    public let tokensOut: Int64?
    public let latencyMs: Int64
    public let status: Int

    private enum CodingKeys: String, CodingKey {
        case ts, callerPkg, requestedModel, servedProvider, servedModel, egress, bytesOut, tokensIn, tokensOut
        case latencyMs, status
    }

    public init(ts: Int64, callerPkg: String, requestedModel: String, servedProvider: String?, servedModel: String?,
                egress: Egress, bytesOut: Int64 = 0, tokensIn: Int64? = nil, tokensOut: Int64? = nil,
                latencyMs: Int64, status: Int) {
        self.ts = ts
        self.callerPkg = callerPkg
        self.requestedModel = requestedModel
        self.servedProvider = servedProvider
        self.servedModel = servedModel
        self.egress = egress
        self.bytesOut = bytesOut
        self.tokensIn = tokensIn
        self.tokensOut = tokensOut
        self.latencyMs = latencyMs
        self.status = status
    }

    /// Tolerates what kotlinx.serialization omits: bytesOut defaults to 0, the nullable fields to null.
    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        ts = try c.decode(Int64.self, forKey: .ts)
        callerPkg = try c.decode(String.self, forKey: .callerPkg)
        requestedModel = try c.decode(String.self, forKey: .requestedModel)
        servedProvider = try c.decodeIfPresent(String.self, forKey: .servedProvider)
        servedModel = try c.decodeIfPresent(String.self, forKey: .servedModel)
        egress = try c.decode(Egress.self, forKey: .egress)
        bytesOut = try c.decodeIfPresent(Int64.self, forKey: .bytesOut) ?? 0
        tokensIn = try c.decodeIfPresent(Int64.self, forKey: .tokensIn)
        tokensOut = try c.decodeIfPresent(Int64.self, forKey: .tokensOut)
        latencyMs = try c.decode(Int64.self, forKey: .latencyMs)
        status = try c.decode(Int.self, forKey: .status)
    }

    /// One JSON object, fixed key order, nil fields omitted. No newline.
    public func jsonLine() -> String {
        var s = "{\"ts\":\(ts),\"callerPkg\":\(JSONText.quote(callerPkg)),\"requestedModel\":\(JSONText.quote(requestedModel))"
        if let p = servedProvider { s += ",\"servedProvider\":\(JSONText.quote(p))" }
        if let m = servedModel { s += ",\"servedModel\":\(JSONText.quote(m))" }
        s += ",\"egress\":\"\(egress.rawValue)\",\"bytesOut\":\(bytesOut)"
        if let t = tokensIn { s += ",\"tokensIn\":\(t)" }
        if let t = tokensOut { s += ",\"tokensOut\":\(t)" }
        s += ",\"latencyMs\":\(latencyMs),\"status\":\(status)}"
        return s
    }
}

public enum LedgerError: Error, Equatable, Sendable {
    case cannotWrite(String)
}

/// Append-only JSONL ledger in Application Support. Every append is fsync'd before it returns and THROWS on any
/// failure: the downloader treats a throw as "do not read the body" (fail-closed, invariant 3).
public final class AsomLedger: DownloadLedger, @unchecked Sendable {
    public static let callerPkg = "asom"

    public let fileUrl: URL
    private let lock = NSLock()

    public init(fileUrl: URL) { self.fileUrl = fileUrl }

    /// Application Support/asom/ledger.jsonl
    public static func defaultFileUrl() -> URL {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory
        return base.appendingPathComponent("asom", isDirectory: true).appendingPathComponent("ledger.jsonl")
    }

    public func append(_ row: RouteRecord) throws {
        lock.lock()
        defer { lock.unlock() }
        do {
            let dir = fileUrl.deletingLastPathComponent()
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            if !FileManager.default.fileExists(atPath: fileUrl.path) {
                guard FileManager.default.createFile(atPath: fileUrl.path, contents: nil) else {
                    throw LedgerError.cannotWrite("cannot create \(fileUrl.path)")
                }
            }
            let handle = try FileHandle(forWritingTo: fileUrl)
            defer { try? handle.close() }
            _ = try handle.seekToEnd()
            try handle.write(contentsOf: Data((row.jsonLine() + "\n").utf8))
            try handle.synchronize()
        } catch let e as LedgerError {
            throw e
        } catch {
            throw LedgerError.cannotWrite(String(describing: error))
        }
    }

    /// DownloadLedger: one `egress=download` row per HTTP request or redirect hop.
    public func record(_ event: DownloadHopEvent) throws {
        try append(event.routeRecord(callerPkg: AsomLedger.callerPkg))
    }

    /// A local inference row: nothing left the device (bytesOut 0).
    public func recordLocal(modelId: String, tokensIn: Int64?, tokensOut: Int64?, latencyMs: Int64, status: Int,
                            nowMs: Int64 = Int64(Date().timeIntervalSince1970 * 1000)) throws {
        try append(RouteRecord(ts: nowMs, callerPkg: AsomLedger.callerPkg, requestedModel: modelId, servedProvider: "local",
                               servedModel: modelId, egress: .local, bytesOut: 0, tokensIn: tokensIn, tokensOut: tokensOut,
                               latencyMs: latencyMs, status: status))
    }

    /// All rows, oldest first. A line that does not parse is skipped.
    public func readAll() -> [RouteRecord] {
        lock.lock()
        defer { lock.unlock() }
        guard let data = try? Data(contentsOf: fileUrl), let text = String(data: data, encoding: .utf8) else { return [] }
        let decoder = JSONDecoder()
        return text.split(separator: "\n", omittingEmptySubsequences: true).compactMap { line in
            try? decoder.decode(RouteRecord.self, from: Data(line.utf8))
        }
    }
}
