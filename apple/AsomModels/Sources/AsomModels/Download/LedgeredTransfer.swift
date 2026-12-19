import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

/// What one HTTP attempt (request plus its redirects) ended in.
enum AttemptOutcome: Sendable, Equatable {
    case result(DownloadResult)
    /// The part file was discarded; run the loop again from zero (416, a 206 whose Content-Range start is wrong).
    case restart
}

/// The ledgered URLSession delegate for ONE attempt. This is the only URLSession delegate in the app.
///
/// Why a foreground default-session data task and not a background session, see D-S2-6: background sessions follow
/// redirects without calling `willPerformHTTPRedirection`, deliver no data callbacks and resume via resumeData, so
/// per-hop ledger rows, the host allow-list, a streaming sha-256 and Range resume would all be impossible.
///
/// Fail-closed ordering, enforced by the delegate:
///  * redirect: host/scheme check, then the hop's ledger row is written synchronously, THEN the completion handler
///    gets the next request. If the row cannot be written the completion handler gets nil and the task is cancelled.
///  * response: the 200/206 (or error) row is written synchronously, THEN `completionHandler(.allow)`. URLSession
///    delivers no `didReceive data` before that, so no body byte is consumed before its row is durable.
/// All delegate callbacks run on one serial OperationQueue, so the mutable state below needs no further locking
/// except where `run` and the cancel handler touch `task`.
final class LedgeredTransfer: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    struct Setup {
        let entry: ModelEntry
        let file: ModelFile
        let layout: ModelLayout
        let ledger: DownloadLedger
        let policy: DownloadPolicy
        let partLength: Int64
        let allowRestart: Bool
        let cancel: CancelToken
        let clock: @Sendable () -> Int64
        let onProgress: @Sendable (Int64, Int64) -> Void
        let bodyObserver: (@Sendable (Int) -> Void)?
        let maxHops: Int
    }

    private let s: Setup
    private let stateLock = NSLock()
    private var task: URLSessionDataTask?
    private var continuation: CheckedContinuation<AttemptOutcome, Never>?
    private var outcome: AttemptOutcome?
    private var finished = false

    // Delegate-queue state.
    private var hopStart: Int64 = 0
    private var hops = 0
    private var currentHost = ""
    private var receivedResponse = false
    private var handle: FileHandle?
    private var hasher = StreamingSHA256()
    private var written: Int64 = 0

    init(_ setup: Setup) {
        s = setup
        super.init()
    }

    private var partUrl: URL { s.layout.part(s.entry.id) }
    private var fileName: String { URL(string: s.file.url)?.lastPathComponent ?? "" }

    // MARK: running

    func run(session: URLSession, request: URLRequest) async -> AttemptOutcome {
        await withCheckedContinuation { (cont: CheckedContinuation<AttemptOutcome, Never>) in
            let t = session.dataTask(with: request)
            stateLock.lock()
            continuation = cont
            task = t
            stateLock.unlock()
            currentHost = request.url?.host ?? ""
            hopStart = s.clock()
            s.cancel.setHandler { [weak self] in self?.cancelTask() }
            t.resume()
        }
    }

    private func cancelTask() {
        stateLock.lock()
        let t = task
        stateLock.unlock()
        t?.cancel()
    }

    private func complete(_ o: AttemptOutcome) {
        stateLock.lock()
        if finished {
            stateLock.unlock()
            return
        }
        finished = true
        let c = continuation
        continuation = nil
        stateLock.unlock()
        s.cancel.setHandler(nil)
        c?.resume(returning: o)
    }

    /// Sets the terminal outcome once; later callbacks see it and refuse further work.
    private func decide(_ o: AttemptOutcome) {
        if outcome == nil { outcome = o }
    }

    private func closeHandle() {
        try? handle?.close()
        handle = nil
    }

    private func recordRow(host: String, status: Int) -> Bool {
        let now = s.clock()
        let event = DownloadHopEvent(modelId: s.entry.id, fileName: fileName, host: host, status: status,
                                     latencyMs: max(0, now - hopStart), ts: now)
        do {
            try s.ledger.record(event)
            hopStart = now
            return true
        } catch {
            decide(.result(.ledgerUnavailable(String(describing: error))))
            return false
        }
    }

    // MARK: redirect (one row per hop, BEFORE the next request is released)

    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        if outcome != nil {
            completionHandler(nil)
            return
        }
        let fromHost = response.url?.host ?? currentHost
        guard recordRow(host: fromHost, status: response.statusCode) else {
            completionHandler(nil)
            task.cancel()
            return
        }
        hops += 1
        if hops > s.maxHops {
            decide(.result(.hostRefused(host: fromHost, reason: "more than \(s.maxHops) redirects")))
            completionHandler(nil)
            task.cancel()
            return
        }
        guard let next = request.url else {
            decide(.result(.http(response.statusCode)))
            completionHandler(nil)
            task.cancel()
            return
        }
        if let why = s.policy.refusal(next) {
            decide(.result(.hostRefused(host: next.host ?? "", reason: why)))
            completionHandler(nil)
            task.cancel()
            return
        }
        var req = request
        req.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
        if s.partLength > 0 {
            req.setValue("bytes=\(s.partLength)-", forHTTPHeaderField: "Range")
        } else {
            req.setValue(nil, forHTTPHeaderField: "Range")
        }
        currentHost = next.host ?? ""
        completionHandler(req)
    }

    // MARK: response (the row is written BEFORE .allow)

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
                    completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
        if outcome != nil {
            completionHandler(.cancel)
            return
        }
        guard let http = response as? HTTPURLResponse else {
            decide(.result(.http(0)))
            completionHandler(.cancel)
            return
        }
        let status = http.statusCode
        guard recordRow(host: http.url?.host ?? currentHost, status: status) else {
            completionHandler(.cancel)
            return
        }
        receivedResponse = true

        if status == 416, s.partLength > 0 {
            try? FileManager.default.removeItem(at: partUrl)
            decide(s.allowRestart ? .restart : .result(.http(416)))
        } else if status == 200 {
            // A 200 to a Range request is a full body: truncate and start over (resume = false).
            do { try openPart(resume: false) } catch { decide(.result(.http(0))) }
        } else if status == 206 {
            let start = Self.contentRangeStart(http.value(forHTTPHeaderField: "Content-Range"))
            if start != s.partLength {
                // The server did not honour our offset: discard the part and, once, restart from zero.
                try? FileManager.default.removeItem(at: partUrl)
                decide(s.allowRestart ? .restart : .result(.http(206)))
            } else {
                do { try openPart(resume: s.partLength > 0) } catch { decide(.result(.http(0))) }
            }
        } else {
            decide(.result(.http(status)))
        }
        completionHandler(outcome == nil ? .allow : .cancel)
    }

    /// Opens .part for writing. resume = true re-hashes the existing bytes so the digest covers the whole file.
    private func openPart(resume: Bool) throws {
        hasher = StreamingSHA256()
        written = 0
        let fm = FileManager.default
        if resume {
            let reader = try FileHandle(forReadingFrom: partUrl)
            defer { try? reader.close() }
            while let chunk = try reader.read(upToCount: 64 * 1024), !chunk.isEmpty {
                hasher.update(chunk)
                written += Int64(chunk.count)
            }
            let w = try FileHandle(forWritingTo: partUrl)
            _ = try w.seekToEnd()
            handle = w
        } else {
            try? fm.removeItem(at: partUrl)
            guard fm.createFile(atPath: partUrl.path, contents: nil) else {
                throw LedgerError.cannotWrite("cannot create \(partUrl.path)")
            }
            handle = try FileHandle(forWritingTo: partUrl)
        }
    }

    static func contentRangeStart(_ value: String?) -> Int64? {
        guard let v = value?.trimmingCharacters(in: .whitespaces), v.lowercased().hasPrefix("bytes ") else { return nil }
        let rest = v.dropFirst("bytes ".count).trimmingCharacters(in: .whitespaces)
        let range = rest.split(separator: "/", maxSplits: 1).first.map(String.init) ?? ""
        let ends = range.split(separator: "-", maxSplits: 1).map(String.init)
        guard ends.count == 2, let start = Int64(ends[0]), Int64(ends[1]) != nil else { return nil }
        return start
    }

    // MARK: body

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        if outcome != nil { return }
        s.bodyObserver?(data.count)
        if s.cancel.isCancelled {
            decide(.result(.cancelled))
            dataTask.cancel()
            return
        }
        if written + Int64(data.count) > s.file.bytes {
            // More bytes than the pinned size: stop, report below.
            decide(.result(.sizeMismatch(expected: s.file.bytes, actual: written + Int64(data.count))))
            closeHandle()
            try? FileManager.default.removeItem(at: partUrl)
            dataTask.cancel()
            return
        }
        do {
            try handle?.write(contentsOf: data)
        } catch {
            decide(.result(.http(0)))
            dataTask.cancel()
            return
        }
        hasher.update(data)
        written += Int64(data.count)
        s.onProgress(written, s.file.bytes)
    }

    // MARK: completion

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        closeHandle()
        if let o = outcome {
            complete(o)
            return
        }
        if let error = error {
            if s.cancel.isCancelled || (error as NSError).code == NSURLErrorCancelled {
                complete(.result(.cancelled))
                return
            }
            // Connect failure before any header: still a network event, so it still gets a row (status 0).
            if !receivedResponse, !recordRow(host: currentHost, status: 0) {
                complete(outcome ?? .result(.http(0)))
                return
            }
            complete(.result(.http(0))) // the part file is kept for resume
            return
        }
        guard written == s.file.bytes else {
            try? FileManager.default.removeItem(at: partUrl)
            complete(.result(.sizeMismatch(expected: s.file.bytes, actual: written)))
            return
        }
        let actual = hasher.hexDigest()
        guard actual == s.file.sha256.lowercased() else {
            try? FileManager.default.removeItem(at: partUrl)
            complete(.result(.hashMismatch(expected: s.file.sha256, actual: actual)))
            return
        }
        complete(.result(Committer(entry: s.entry, layout: s.layout, clock: s.clock).commit(sha: actual)))
    }
}
