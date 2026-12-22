import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

/// Resumable, sha256-verified, fail-closed FOREGROUND model downloader (twin of Kotlin ModelDownloader).
///
/// Invariants (each tested on Linux against a loopback server, see Tests/AsomModelsTests/ModelDownloaderTests.swift):
///  * every HTTP request/redirect hop writes ONE ledger row before any body byte is consumed; a ledger failure aborts
///    the transfer with `.ledgerUnavailable` and zero body bytes consumed;
///  * each hop must be https (loopback http only under the internal test flag) with a host on `file.hosts`;
///  * a file is accepted only if size == entry bytes AND sha256 == entry sha256 (then atomically moved into place);
///  * resume = a NEW request to the ORIGINAL url with `Range: bytes=<partLength>-` (it re-redirects and writes new rows);
///    a 206 is accepted only when its Content-Range starts at the part length.
///
/// iOS: the transfer is wrapped in UIApplication.beginBackgroundTask for a few seconds of grace. When the app is
/// suspended the task is cancelled (the .part file is kept) and the download resumes by Range when the user returns.
/// This is the honest cost of D-S2-6 (no background URLSession). watchOS: no grace; same suspend-and-resume behaviour.
public final class ModelDownloader: @unchecked Sendable {
    public static let maxHops = 5

    private let ledger: DownloadLedger
    private let wifiOnly: Bool
    private let clock: @Sendable () -> Int64
    private let freeSpace: @Sendable (URL) -> Int64
    private let allowLoopbackHttpForTests: Bool
    /// Tests only: called with the size of every body chunk the delegate consumes.
    var bodyObserver: (@Sendable (Int) -> Void)?

    public convenience init(ledger: DownloadLedger, wifiOnly: Bool = true) {
        self.init(ledger: ledger, wifiOnly: wifiOnly,
                  clock: { Int64(Date().timeIntervalSince1970 * 1000) },
                  freeSpace: { StorageProbe.freeBytes(at: $0) },
                  allowLoopbackHttpForTests: false)
    }

    /// Internal: the test seams (clock, free space, loopback cleartext). Never set in production code.
    init(ledger: DownloadLedger, wifiOnly: Bool, clock: @escaping @Sendable () -> Int64,
         freeSpace: @escaping @Sendable (URL) -> Int64, allowLoopbackHttpForTests: Bool) {
        self.ledger = ledger
        self.wifiOnly = wifiOnly
        self.clock = clock
        self.freeSpace = freeSpace
        self.allowLoopbackHttpForTests = allowLoopbackHttpForTests
    }

    public func download(entry: ModelEntry, layout: ModelLayout, cancel: CancelToken = CancelToken(),
                         onProgress: @escaping @Sendable (Int64, Int64) -> Void = { _, _ in }) async -> DownloadResult {
        guard let file = entry.files.first else { return .hostRefused(host: "", reason: "model has no file") }
        let dir = layout.dir(entry.id)
        do {
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        } catch {
            return .http(0)
        }
        let part = layout.part(entry.id)
        var restarted = false
        let policy = DownloadPolicy(hosts: file.hosts, allowLoopbackHttpForTests: allowLoopbackHttpForTests)

        while true {
            var partLen = Self.fileSize(part)
            if partLen > file.bytes {
                try? FileManager.default.removeItem(at: part)
                partLen = 0
            }
            if partLen == file.bytes { return finish(entry: entry, layout: layout) }
            let remaining = file.bytes - partLen
            let free = freeSpace(dir)
            if free < remaining { return .insufficientStorage(needed: remaining, free: free) }
            if cancel.isCancelled { return .cancelled }
            guard let url = URL(string: file.url) else { return .hostRefused(host: "", reason: "unparseable url") }
            if let why = policy.refusal(url) { return .hostRefused(host: url.host ?? "", reason: why) }

            let outcome = await attempt(entry: entry, file: file, layout: layout, url: url, policy: policy, partLength: partLen,
                                        allowRestart: !restarted, cancel: cancel, onProgress: onProgress)
            switch outcome {
            case .result(let r): return r
            case .restart: restarted = true
            }
        }
    }

    private func attempt(entry: ModelEntry, file: ModelFile, layout: ModelLayout, url: URL, policy: DownloadPolicy,
                         partLength: Int64, allowRestart: Bool, cancel: CancelToken,
                         onProgress: @escaping @Sendable (Int64, Int64) -> Void) async -> AttemptOutcome {
        let transfer = LedgeredTransfer(.init(
            entry: entry, file: file, layout: layout, ledger: ledger, policy: policy, partLength: partLength,
            allowRestart: allowRestart, cancel: cancel, clock: clock, onProgress: onProgress,
            bodyObserver: bodyObserver, maxHops: Self.maxHops))
        let config = NetworkPolicy.makeConfiguration(wifiOnly: wifiOnly)
        let queue = OperationQueue()
        queue.maxConcurrentOperationCount = 1
        queue.name = "asom.download.\(entry.id)"
        let session = URLSession(configuration: config, delegate: transfer, delegateQueue: queue)

        var req = URLRequest(url: url)
        req.httpMethod = "GET"
        req.setValue("asom-model-download", forHTTPHeaderField: "User-Agent")
        req.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
        if partLength > 0 { req.setValue("bytes=\(partLength)-", forHTTPHeaderField: "Range") }

        let outcome = await BackgroundGrace.run(name: "asom-model-download", onExpire: { cancel.cancel() }) {
            await withTaskCancellationHandler {
                await transfer.run(session: session, request: req)
            } onCancel: {
                cancel.cancel()
            }
        }
        session.finishTasksAndInvalidate()
        return outcome
    }

    /// The part already holds the full byte count (e.g. a previous run died before the move).
    private func finish(entry: ModelEntry, layout: ModelLayout) -> DownloadResult {
        guard let file = entry.files.first else { return .hostRefused(host: "", reason: "model has no file") }
        let part = layout.part(entry.id)
        guard let actual = try? FileHashing.sha256Hex(of: part) else { return .http(0) }
        if actual != file.sha256.lowercased() {
            try? FileManager.default.removeItem(at: part)
            return .hashMismatch(expected: file.sha256, actual: actual)
        }
        return Committer(entry: entry, layout: layout, clock: clock).commit(sha: actual)
    }

    /// Offline import: accepted only on a size AND sha256 match; writes no ledger row (no network event).
    public func importLocalFile(_ source: URL, entry: ModelEntry, layout: ModelLayout) -> DownloadResult {
        guard let f = entry.files.first else { return .hostRefused(host: "", reason: "model has no file") }
        let size = Self.fileSize(source)
        if size != f.bytes { return .sizeMismatch(expected: f.bytes, actual: size) }
        guard let actual = try? FileHashing.sha256Hex(of: source) else { return .http(0) }
        if actual != f.sha256.lowercased() { return .hashMismatch(expected: f.sha256, actual: actual) }
        do {
            try FileManager.default.createDirectory(at: layout.dir(entry.id), withIntermediateDirectories: true)
            let part = layout.part(entry.id)
            try? FileManager.default.removeItem(at: part)
            try FileManager.default.copyItem(at: source, to: part)
        } catch {
            return .http(0)
        }
        return Committer(entry: entry, layout: layout, clock: clock).commit(sha: actual)
    }

    static func fileSize(_ fileUrl: URL) -> Int64 {
        let attrs = try? FileManager.default.attributesOfItem(atPath: fileUrl.path)
        return (attrs?[.size] as? NSNumber)?.int64Value ?? 0
    }
}
