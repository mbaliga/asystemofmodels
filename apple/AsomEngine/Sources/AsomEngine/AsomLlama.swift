import Foundation

/// The on-device engine. One model at a time, one request at a time (requests queue in submission order).
///
/// Concurrency design: decode work runs on a private serial queue, never on the actor, so cancel(),
/// stats() and suspendGPU() stay responsive during a long prefill. cancel() flips a flag that is checked
/// between tokens AND by an abort callback installed with llama_set_abort_callback, which interrupts a
/// running prefill. Without a native engine (stub) every load/generate fails with engineAbsent.
public actor AsomLlama {
    public nonisolated let info: EngineInfo

    private struct LoadParams {
        var path: URL
        var bytes: UInt64
        var kvBytesPerToken: UInt64
        var nCtx: Int32
        var nGpuLayers: Int32
    }

    private let config: AsomEngineConfig
    private let native = NativeEngine()
    private let jobs = JobRegistry()
    private let statsBox = StatsBox()
    private let queue = DispatchQueue(label: "xyz.mdhv.asom.engine", qos: .userInitiated)
    private var loadedParams: LoadParams?
    private var gpuSuspended = false

    public init(config: AsomEngineConfig) {
        self.config = config
        self.info = EngineInfo(
            name: AsomEngineBuild.engineName,
            engineCommit: NativeEngine.present ? AsomEngineBuild.engineCommit : "absent",
            backend: NativeEngine.compiledBackend,
            present: NativeEngine.present
        )
    }

    // MARK: lifecycle

    public func load(path: URL, bytes: UInt64, kvBytesPerToken: UInt64, nCtx: Int32, nGpuLayers: Int32) throws {
        guard NativeEngine.present else { throw AsomEngineError.engineAbsent }
        guard FileManager.default.fileExists(atPath: path.path) else { throw AsomEngineError.modelAbsent }
        let needed = RamRule.need(bytes: bytes, kvBytesPerToken: kvBytesPerToken, nCtx: nCtx)
        let available = config.availableMemoryOverride ?? RamRule.availableBytes()
        guard needed <= available else { throw AsomEngineError.modelOOM(needed: needed, available: available) }

        var gpu = nGpuLayers
        #if targetEnvironment(simulator) || os(watchOS)
        gpu = 0   // simulators and the watch run on the CPU only
        #endif
        let params = LoadParams(path: path, bytes: bytes, kvBytesPerToken: kvBytesPerToken, nCtx: nCtx, nGpuLayers: gpu)
        try performLoad(params)
        loadedParams = params
        gpuSuspended = false
        statsBox.update { $0.gpuSuspended = false }
    }

    private func performLoad(_ p: LoadParams) throws {
        jobs.cancelAll()
        let threads = config.nThreads
        let batch = config.nBatch
        let result = try native.locked { () throws -> NativeEngine.LoadResult in
            try native.load(path: p.path.path, nCtx: p.nCtx, nGpuLayers: p.nGpuLayers, nThreads: threads, nBatch: batch)
        }
        let effective = (p.nGpuLayers != 0 && NativeEngine.compiledBackend == "metal") ? "metal" : "cpu"
        statsBox.update {
            $0.loaded = true
            $0.backend = effective
            $0.modelBytes = p.bytes
            $0.nCtx = Int(p.nCtx)
            $0.vocabSize = result.vocabSize
        }
    }

    public func unload() {
        jobs.cancelAll()
        native.locked { native.unload() }
        loadedParams = nil
        gpuSuspended = false
        statsBox.update { s in
            let totals = s.totalGeneratedTokens
            s = EngineStats()
            s.totalGeneratedTokens = totals
        }
    }

    /// iOS forbids GPU work in the background: the app calls this on willResignActive. A model that was
    /// loaded with GPU layers is released (running requests are cancelled) and reloaded lazily by the next
    /// request. A CPU-only load (simulator, watchOS, nGpuLayers 0) is left alone.
    public func suspendGPU() {
        guard let p = loadedParams, p.nGpuLayers != 0, !gpuSuspended else { return }
        jobs.cancelAll()
        native.locked { native.unload() }
        gpuSuspended = true
        statsBox.update {
            $0.loaded = false
            $0.gpuSuspended = true
        }
    }

    public func stats() -> EngineStats {
        statsBox.read()
    }

    public func cancel() {
        jobs.cancelAll()
    }

    // MARK: generation

    public func generate(prompt: String, params: GenParams) -> AsyncThrowingStream<String, Error> {
        submit(params: params) { native in
            try native.tokenize(prompt, addSpecial: true, parseSpecial: false)
        }
    }

    public func chat(messages: [ChatMessage], params: GenParams) -> AsyncThrowingStream<String, Error> {
        submit(params: params) { native in
            let rendered = try native.renderChat(messages)
            // A real template carries its own special tokens (parse them, add none); the fallback join needs BOS.
            return try native.tokenize(rendered.text, addSpecial: !rendered.usedTemplate, parseSpecial: rendered.usedTemplate)
        }
    }

    /// Mean negative log-likelihood (nats per token) of `text`, scored in windows of
    /// min(nCtx, trained context, nBatch) tokens with a fresh KV cache per window.
    public func nll(text: String) throws -> Double {
        guard NativeEngine.present else { throw AsomEngineError.engineAbsent }
        try resumeIfSuspended()
        return try native.locked { () throws -> Double in
            guard native.isLoaded else { throw AsomEngineError.modelAbsent }
            return try native.nll(text: text)
        }
    }

    private func resumeIfSuspended() throws {
        guard gpuSuspended, let p = loadedParams else { return }
        try performLoad(p)
        gpuSuspended = false
        statsBox.update { $0.gpuSuspended = false }
    }

    private func submit(params: GenParams, prepare: @escaping @Sendable (NativeEngine) throws -> [Int32]) -> AsyncThrowingStream<String, Error> {
        let (stream, continuation) = AsyncThrowingStream<String, Error>.makeStream()
        guard NativeEngine.present else {
            continuation.finish(throwing: AsomEngineError.engineAbsent)
            return stream
        }
        do {
            try resumeIfSuspended()
        } catch {
            continuation.finish(throwing: error)
            return stream
        }
        let job = JobState()
        jobs.add(job)
        continuation.onTermination = { @Sendable reason in
            if case .cancelled = reason { job.cancel() }   // the consumer went away
        }
        let native = self.native
        let registry = self.jobs
        let statsBox = self.statsBox
        queue.async {
            defer { registry.remove(job) }
            do {
                try native.locked {
                    if job.isCancelled { throw AsomEngineError.cancelled }
                    guard native.isLoaded else { throw AsomEngineError.modelAbsent }
                    let tokens = try prepare(native)
                    let nCtx = Int(native.nCtx)
                    let maxNew = try OverflowRule.check(promptTokens: tokens.count, maxTokens: params.maxTokens, nCtx: nCtx)

                    var assembler = Utf8Assembler()
                    var matcher = StopMatcher(stops: params.stop)
                    let t0 = DispatchTime.now().uptimeNanoseconds
                    var firstAt: UInt64 = 0
                    var stoppedByStopString = false
                    let generated = try native.generate(tokens: tokens, maxNew: maxNew, params: params, job: job) { bytes in
                        if firstAt == 0 { firstAt = DispatchTime.now().uptimeNanoseconds }
                        let text = assembler.append(bytes)
                        if text.isEmpty { return true }
                        let r = matcher.push(text)
                        if !r.emit.isEmpty { continuation.yield(r.emit) }
                        if r.stopped { stoppedByStopString = true }
                        return !r.stopped
                    }
                    if !stoppedByStopString {
                        let tail = matcher.push(assembler.flush())
                        let rest = tail.emit + (tail.stopped ? "" : matcher.flush())
                        if !rest.isEmpty { continuation.yield(rest) }
                    }

                    let t1 = DispatchTime.now().uptimeNanoseconds
                    let ttftMs = firstAt == 0 ? 0 : Double(firstAt - t0) / 1_000_000
                    let totalMs = max(Double(t1 - t0) / 1_000_000, 1)
                    let genMs = max(totalMs - ttftMs, 1)
                    let tps = Double(generated) * 1000.0 / (generated > 1 ? genMs : totalMs)
                    statsBox.update {
                        $0.lastPromptTokens = tokens.count
                        $0.lastGeneratedTokens = generated
                        $0.lastTimeToFirstTokenMs = ttftMs
                        $0.lastTokensPerSecond = tps
                        $0.totalGeneratedTokens += generated
                    }
                }
                continuation.finish()
            } catch {
                continuation.finish(throwing: error)
            }
        }
        return stream
    }
}
