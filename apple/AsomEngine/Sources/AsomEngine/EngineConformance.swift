import Foundation

public enum CheckStatus: String, Sendable {
    case pass = "PASS"
    case fail = "FAIL"
    case skipped = "SKIPPED"
    case absent = "ABSENT"
}

public struct CheckResult: Sendable, Equatable {
    public let id: String
    public let status: CheckStatus
    public let detail: String
    public let millis: Int
}

/// - instruct: run C6 (the loaded model is instruction-tuned and can answer "2+3").
/// - overflowEngine: a second engine with the SAME model loaded at nCtx 128 (C5).
/// - longPrompt: a prompt of >= 1500 tokens, run against an nCtx 2048 engine (C4b).
/// - nllText: the pinned public-domain sample for the perplexity check.
public struct ConformanceOptions: @unchecked Sendable {
    public var instruct: Bool
    public var overflowEngine: AsomLlama?
    public var longPrompt: String?
    public var nllText: String?
    public var cancelBudgetMs: Int
    /// Run only these ids (C1 always runs); the others are reported SKIPPED. nil = every check.
    public var only: Set<String>?

    public init(instruct: Bool = false, overflowEngine: AsomLlama? = nil, longPrompt: String? = nil, nllText: String? = nil, cancelBudgetMs: Int = 1000, only: Set<String>? = nil) {
        self.only = only
        self.instruct = instruct
        self.overflowEngine = overflowEngine
        self.longPrompt = longPrompt
        self.nllText = nllText
        self.cancelBudgetMs = cancelBudgetMs
    }
}

/// Twin of the Kotlin EngineConformance (core/inference-api): same ids, same pass rules.
/// C1 model loaded, C2 16-token greedy reply, C3 two seeded greedy runs byte-equal,
/// C4a cancel during generation (<= budget, next request works), C4b cancel during prefill,
/// C5 typed context overflow at nCtx 128, C6 instruct "2+3" contains 5, C7 speed (informational),
/// NLL mean negative log-likelihood finite and below ln(n_vocab).
public enum EngineConformance {
    public static let allIds = ["C1", "C2", "C3", "C4a", "C4b", "C5", "C6", "C7", "NLL"]

    public static func run(engine: AsomLlama, options: ConformanceOptions = ConformanceOptions()) async -> [CheckResult] {
        guard engine.info.present else {
            return allIds.map { CheckResult(id: $0, status: .absent, detail: "no local engine present", millis: 0) }
        }
        var out: [CheckResult] = []
        let c1 = await timed("C1") {
            let s = await engine.stats()
            return s.loaded ? (.pass, "model loaded; backend=\(s.backend) nCtx=\(s.nCtx) vocab=\(s.vocabSize)") : (.fail, "no model loaded")
        }
        out.append(c1)
        if c1.status != .pass {
            out += allIds.dropFirst().map { CheckResult(id: $0, status: .skipped, detail: "model not loaded", millis: 0) }
            return out
        }
        func want(_ id: String) -> Bool { options.only?.contains(id) ?? true }
        func gate(_ id: String, _ body: () async -> CheckResult) async -> CheckResult {
            if want(id) { return await body() }
            return CheckResult(id: id, status: .skipped, detail: "not selected", millis: 0)
        }
        out.append(await gate("C2") { await timed("C2") {
            let t = try await text(engine, "Say hello.", maxTokens: 16)
            return t.isEmpty ? (.fail, "empty content") : (.pass, "16-token greedy reply: \(oneLine(t, 40))")
        } })
        out.append(await gate("C3") { await timed("C3") {
            let a = try await text(engine, "Count slowly.", maxTokens: 32, seed: 42)
            let b = try await text(engine, "Count slowly.", maxTokens: 32, seed: 42)
            if a.isEmpty { return (.fail, "empty content") }
            return a == b ? (.pass, "two greedy runs byte-equal (\(a.count) chars)") : (.fail, "runs differ: '\(oneLine(a, 40))' vs '\(oneLine(b, 40))'")
        } })
        out.append(await gate("C4a") { await cancelDuringGeneration(engine, options) })
        out.append(await gate("C4b") { await cancelDuringPrefill(engine, options) })
        out.append(await gate("C5") { await overflow(options) })
        if options.instruct && want("C6") {
            out.append(await timed("C6") {
                let t = try await text(engine, "What is 2+3? Reply with only the number.", maxTokens: 16)
                return t.contains("5") ? (.pass, "reply contains 5: '\(oneLine(t, 40))'") : (.fail, "reply does not contain 5: '\(oneLine(t, 60))'")
            })
        } else {
            out.append(CheckResult(id: "C6", status: .skipped, detail: options.instruct ? "not selected" : "not an instruct model", millis: 0))
        }
        out.append(await gate("C7") { await timed("C7") { try await speed(engine) } })
        out.append(await gate("NLL") { await nllCheck(engine, options) })
        return out
    }

    // MARK: checks

    private static func cancelDuringGeneration(_ engine: AsomLlama, _ o: ConformanceOptions) async -> CheckResult {
        await timed("C4a") {
            let stream = await engine.chat(messages: [ChatMessage(role: "user", content: "Write a long story.")], params: greedy(1000))
            let box = RunBox()
            let task = Task { await box.consume(stream) }
            guard await box.waitForFirstChunk(timeoutMs: 120_000) else {
                await engine.cancel()
                _ = await task.value
                return (.fail, "no token within 120 s")
            }
            let t0 = nowNs()
            await engine.cancel()
            _ = await task.value
            let ms = elapsedMs(since: t0)
            if ms > o.cancelBudgetMs { return (.fail, "cancel took \(ms) ms (budget \(o.cancelBudgetMs))") }
            if let e = box.error, e != .cancelled { return (.fail, "stream ended with \(e)") }
            let next = try await text(engine, "Say hi.", maxTokens: 8)
            return next.isEmpty ? (.fail, "next request after cancel returned empty content") : (.pass, "cancelled in \(ms) ms; next request ok")
        }
    }

    private static func cancelDuringPrefill(_ engine: AsomLlama, _ o: ConformanceOptions) async -> CheckResult {
        guard let prompt = o.longPrompt else {
            return CheckResult(id: "C4b", status: .skipped, detail: "no longPrompt supplied", millis: 0)
        }
        return await timed("C4b") {
            let stream = await engine.generate(prompt: prompt, params: greedy(64))
            let box = RunBox()
            let task = Task { await box.consume(stream) }
            try? await Task.sleep(nanoseconds: 50_000_000)
            let t0 = nowNs()
            await engine.cancel()
            _ = await task.value
            let ms = elapsedMs(since: t0)
            let where_ = box.gotChunk ? "abortHitPrefill=false (generation had started)" : "abortHitPrefill=true (no token yet)"
            if let e = box.error, e != .cancelled { return (.fail, "stream ended with \(e); \(where_)") }
            return ms > o.cancelBudgetMs ? (.fail, "cancel 50 ms after submit took \(ms) ms; \(where_)") : (.pass, "cancelled in \(ms) ms; \(where_)")
        }
    }

    private static func overflow(_ o: ConformanceOptions) async -> CheckResult {
        guard let e = o.overflowEngine else {
            return CheckResult(id: "C5", status: .skipped, detail: "no overflowEngine (nCtx 128) supplied", millis: 0)
        }
        return await timed("C5") {
            let big = (1...400).map { "word\($0)" }.joined(separator: " ")
            if let miss = await expectOverflow(e, big, maxTokens: nil) { return (.fail, "a >= 200-token prompt on an nCtx 128 engine: \(miss)") }
            if let miss = await expectOverflow(e, "Hi.", maxTokens: 100_000) { return (.fail, "prompt + maxTokens > nCtx: \(miss)") }
            _ = try await text(e, "Hi.", maxTokens: nil)
            return (.pass, "overflow typed (prompt, and prompt + maxTokens); short prompt without maxTokens completed")
        }
    }

    /// nil when contextOverflow was thrown; otherwise a description of what happened instead.
    private static func expectOverflow(_ e: AsomLlama, _ prompt: String, maxTokens: Int?) async -> String? {
        do {
            _ = try await text(e, prompt, maxTokens: maxTokens)
            return "did not throw contextOverflow"
        } catch let err as AsomEngineError {
            if case .contextOverflow = err { return nil }
            return "expected contextOverflow, got \(err)"
        } catch {
            return "expected contextOverflow, got \(error)"
        }
    }

    private static func speed(_ engine: AsomLlama) async throws -> (CheckStatus, String) {
        var chunks = 0
        for try await _ in await engine.chat(messages: [ChatMessage(role: "user", content: "Tell me about the sea.")], params: greedy(32)) {
            chunks += 1
        }
        if chunks == 0 { return (.fail, "stream produced no chunks") }
        let s = await engine.stats()
        return (.pass, String(format: "ttftMs=%.0f tokPerSec=%.1f", s.lastTimeToFirstTokenMs, s.lastTokensPerSecond) + " tokens=\(s.lastGeneratedTokens)")
    }

    private static func nllCheck(_ engine: AsomLlama, _ o: ConformanceOptions) async -> CheckResult {
        guard let sample = o.nllText else {
            return CheckResult(id: "NLL", status: .skipped, detail: "no nllText supplied", millis: 0)
        }
        return await timed("NLL") {
            let v = try await engine.nll(text: sample)
            let vocab = await engine.stats().vocabSize
            let bound = log(Double(max(vocab, 2)))
            if !v.isFinite { return (.fail, "nll is not finite: \(v)") }
            return v < bound
                ? (.pass, String(format: "nll=%.3f nats/token < ln(%.0f)=%.3f", v, Double(vocab), bound))
                : (.fail, String(format: "nll=%.3f is not below ln(%.0f)=%.3f", v, Double(vocab), bound))
        }
    }

    // MARK: helpers

    private static func greedy(_ maxTokens: Int?, seed: UInt32? = nil) -> GenParams {
        GenParams(maxTokens: maxTokens, temperature: 0, topP: 1, seed: seed, stop: [])
    }

    private static func text(_ e: AsomLlama, _ prompt: String, maxTokens: Int?, seed: UInt32? = nil) async throws -> String {
        var s = ""
        for try await piece in await e.chat(messages: [ChatMessage(role: "user", content: prompt)], params: greedy(maxTokens, seed: seed)) {
            s += piece
        }
        return s
    }

    private static func timed(_ id: String, _ body: () async throws -> (CheckStatus, String)) async -> CheckResult {
        let t0 = nowNs()
        do {
            let (st, d) = try await body()
            return CheckResult(id: id, status: st, detail: d, millis: elapsedMs(since: t0))
        } catch {
            return CheckResult(id: id, status: .fail, detail: "threw \(error)", millis: elapsedMs(since: t0))
        }
    }

    private static func nowNs() -> UInt64 { DispatchTime.now().uptimeNanoseconds }
    private static func elapsedMs(since t0: UInt64) -> Int { Int((nowNs() - t0) / 1_000_000) }
    private static func oneLine(_ s: String, _ n: Int) -> String { String(s.prefix(n)).replacingOccurrences(of: "\n", with: " ") }
}

/// Consumes a stream on a Task and records whether a chunk arrived and how it ended.
private final class RunBox: @unchecked Sendable {
    private let lock = NSLock()
    private var chunk = false
    private var err: AsomEngineError?

    var gotChunk: Bool {
        lock.lock()
        defer { lock.unlock() }
        return chunk
    }

    var error: AsomEngineError? {
        lock.lock()
        defer { lock.unlock() }
        return err
    }

    private func markChunk() {
        lock.lock()
        chunk = true
        lock.unlock()
    }

    private func setError(_ e: Error) {
        lock.lock()
        err = (e as? AsomEngineError) ?? .native("\(e)")
        lock.unlock()
    }

    func consume(_ stream: AsyncThrowingStream<String, Error>) async {
        do {
            for try await _ in stream { markChunk() }
        } catch {
            setError(error)
        }
    }

    func waitForFirstChunk(timeoutMs: Int) async -> Bool {
        var waited = 0
        while waited < timeoutMs {
            if gotChunk { return true }
            if error != nil { return false }
            try? await Task.sleep(nanoseconds: 5_000_000)
            waited += 5
        }
        return gotChunk
    }
}
