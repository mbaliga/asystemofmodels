import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

// The only directory of the Apple tree allowed to use networking APIs (guard rule R5, apple/App/ci/check_apple_hyle.py).

/// One HTTP request (including each redirect hop) of a model download. The ledger row for the hop is built from this
/// event (`routeRecord`); `status` is 0 when connect/IO failed before headers arrived.
public struct DownloadHopEvent: Sendable, Equatable {
    public let modelId: String
    public let fileName: String
    public let host: String
    public let status: Int
    public let latencyMs: Int64
    public let ts: Int64

    public init(modelId: String, fileName: String, host: String, status: Int, latencyMs: Int64, ts: Int64) {
        self.modelId = modelId
        self.fileName = fileName
        self.host = host
        self.status = status
        self.latencyMs = latencyMs
        self.ts = ts
    }

    public func routeRecord(callerPkg: String) -> RouteRecord {
        RouteRecord(ts: ts, callerPkg: callerPkg, requestedModel: modelId, servedProvider: host, servedModel: fileName,
                    egress: .download, bytesOut: 0, latencyMs: latencyMs, status: status)
    }
}

/// Persists one `egress=download` ledger row per HTTP request or redirect hop.
///
/// Contract: `record` MUST persist synchronously (durably) and MUST THROW if it cannot. The downloader calls it from the
/// URLSession delegate as soon as response headers (or a redirect) arrive and BEFORE it lets any body byte through
/// (`completionHandler(.allow)` / the redirect completion handler). A throw aborts the transfer with
/// `DownloadResult.ledgerUnavailable`. A sink that swallows errors or buffers rows for later violates invariant 3.
public protocol DownloadLedger: Sendable {
    func record(_ event: DownloadHopEvent) throws
}

public enum DownloadResult: Sendable, Equatable {
    case ok(file: URL, sha256: String, bytes: Int64)
    case hashMismatch(expected: String, actual: String)
    case sizeMismatch(expected: Int64, actual: Int64)
    case hostRefused(host: String, reason: String)
    /// Non-success HTTP status, or 0 for a connect / mid-stream IO failure (the part file is kept for resume).
    case http(Int)
    case insufficientStorage(needed: Int64, free: Int64)
    case cancelled
    case ledgerUnavailable(String)
}

/// Cooperative cancellation. `cancel()` also cancels the in-flight URLSession task (via the registered handler).
public final class CancelToken: @unchecked Sendable {
    private let lock = NSLock()
    private var flag = false
    private var handler: (@Sendable () -> Void)?

    public init() {}

    public var isCancelled: Bool {
        lock.lock()
        defer { lock.unlock() }
        return flag
    }

    public func cancel() {
        lock.lock()
        flag = true
        let h = handler
        lock.unlock()
        h?()
    }

    /// Registers the handler run on cancel; runs it at once if already cancelled.
    func setHandler(_ h: (@Sendable () -> Void)?) {
        lock.lock()
        handler = h
        let already = flag
        lock.unlock()
        if already { h?() }
    }
}

/// Wi-Fi-only policy. `allowsExpensiveNetworkAccess = false` alone is NOT Wi-Fi-only (a Wi-Fi hotspot is "expensive",
/// ordinary cellular is not always flagged), so all three flags are set together; with the toggle off all three are true.
public enum NetworkPolicy {
    public static func apply(to config: URLSessionConfiguration, wifiOnly: Bool) {
        config.allowsCellularAccess = !wifiOnly
        #if canImport(Darwin)
        config.allowsExpensiveNetworkAccess = !wifiOnly
        config.allowsConstrainedNetworkAccess = !wifiOnly
        #endif
    }

    /// A foreground, default-session configuration (never a background configuration: D-S2-6).
    public static func makeConfiguration(wifiOnly: Bool) -> URLSessionConfiguration {
        let config = URLSessionConfiguration.default
        apply(to: config, wifiOnly: wifiOnly)
        // waitsForConnectivity is unavailable in swift-corelibs-foundation and defaults to false on Darwin.
        config.timeoutIntervalForRequest = 60
        return config
    }
}

/// https only, host on the file's allow-list. Cleartext http is allowed only to LOOPBACK and only when the internal
/// test flag is set.
struct DownloadPolicy: Sendable {
    let hosts: [String]
    let allowLoopbackHttpForTests: Bool

    func refusal(_ url: URL) -> String? {
        let host = url.host ?? ""
        switch url.scheme?.lowercased() {
        case "https": break
        case "http":
            if !(allowLoopbackHttpForTests && Self.isLoopback(host)) { return "cleartext http is refused" }
        default:
            return "scheme '\(url.scheme ?? "")' is refused"
        }
        if hosts.isEmpty || !HostPattern.matches(host, hosts) { return "host '\(host)' is not in the file's allowed hosts" }
        return nil
    }

    static func isLoopback(_ host: String) -> Bool {
        let h = host.replacingOccurrences(of: "[", with: "").replacingOccurrences(of: "]", with: "")
        if h == "localhost" || h == "::1" { return true }
        let parts = h.split(separator: ".", omittingEmptySubsequences: false)
        return parts.count == 4 && parts[0] == "127" && parts.allSatisfy { !$0.isEmpty && $0.count <= 3 && $0.allSatisfy { $0.isNumber } }
    }
}

/// Commits a verified part file: atomic replace, then verified.json.
struct Committer {
    let entry: ModelEntry
    let layout: ModelLayout
    let clock: @Sendable () -> Int64

    func commit(sha: String) -> DownloadResult {
        guard let file = entry.files.first else { return .hostRefused(host: "", reason: "model has no file") }
        let part = layout.part(entry.id)
        let dest = layout.weights(entry.id)
        do {
            if FileManager.default.fileExists(atPath: dest.path) {
                _ = try FileManager.default.replaceItemAt(dest, withItemAt: part)
            } else {
                try FileManager.default.moveItem(at: part, to: dest)
            }
            let rec = VerifiedRecord(modelId: entry.id, sha256: sha, bytes: file.bytes, revision: file.revision,
                                     verifiedAt: VerifiedRecord.iso8601(clock()))
            try Data(rec.jsonString().utf8).write(to: layout.verified(entry.id), options: .atomic)
        } catch {
            return .http(0)
        }
        return .ok(file: dest, sha256: sha, bytes: file.bytes)
    }
}
