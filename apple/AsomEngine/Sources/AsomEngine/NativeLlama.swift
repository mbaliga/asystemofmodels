import Foundation

// REAL engine: compiled when the llama.xcframework (iOS, macOS) or LlamaWatch.xcframework (watchOS) is linked.
// The watch slice is a separate module (LlamaWatch) over the same llama.h, so the calls below are identical.
// The engine performs no network I/O: the build passes the mandatory CMake options of tools/engine/README.md
// and every binary is checked with tools/engine/check_no_network_symbols.py.
//
// UNVERIFIED until apple-engine.yml has run (authoring container: no Swift toolchain).
#if (os(watchOS) && canImport(LlamaWatch)) || (!os(watchOS) && canImport(llama))

#if os(watchOS)
import LlamaWatch
#else
import llama
#endif

/// ggml calls this from its compute threads; a true return aborts llama_decode (it then returns 2).
private func asomAbortCallback(_ data: UnsafeMutableRawPointer?) -> Bool {
    guard let data = data else { return false }
    return Unmanaged<JobState>.fromOpaque(data).takeUnretainedValue().isCancelled
}

private func asomQuietLog(_ level: ggml_log_level, _ text: UnsafePointer<CChar>?, _ userData: UnsafeMutableRawPointer?) {}

private let backendOnce: Void = {
    llama_log_set(asomQuietLog, nil)
    llama_backend_init()
}()

/// Not thread-safe by itself: every call goes through locked(_:), which AsomLlama takes for a whole request.
final class NativeEngine: @unchecked Sendable {
    static let present = true

    static let compiledBackend: String = {
        #if os(watchOS) || targetEnvironment(simulator)
        return "cpu"
        #else
        return "metal"
        #endif
    }()

    struct LoadResult {
        var vocabSize: Int
    }

    private let mutex = NSLock()
    private var model: OpaquePointer?
    private var ctx: OpaquePointer?
    private var vocab: OpaquePointer?
    private var nBatch: Int32 = 512
    private var nCtxTrain: Int32 = 0
    private(set) var nCtx: Int32 = 0

    var isLoaded: Bool { ctx != nil }

    deinit {
        unload()
    }

    func locked<T>(_ body: () throws -> T) rethrows -> T {
        mutex.lock()
        defer { mutex.unlock() }
        return try body()
    }

    // MARK: load / unload

    func load(path: String, nCtx: Int32, nGpuLayers: Int32, nThreads: Int32?, nBatch: Int32) throws -> LoadResult {
        unload()
        _ = backendOnce

        var mp = llama_model_default_params()
        mp.n_gpu_layers = nGpuLayers
        guard let m = llama_model_load_from_file(path, mp) else {
            throw AsomEngineError.native("llama_model_load_from_file failed for \(path)")
        }

        var cp = llama_context_default_params()
        cp.n_ctx = UInt32(nCtx)
        cp.n_batch = UInt32(nBatch)
        cp.n_ubatch = UInt32(nBatch)
        let auto: Int
        #if os(watchOS)
        auto = 2
        #else
        auto = max(1, min(ProcessInfo.processInfo.activeProcessorCount, 6))
        #endif
        let threads = Int32(nThreads.map { Int($0) } ?? auto)
        cp.n_threads = threads
        cp.n_threads_batch = threads
        if nGpuLayers == 0 {
            // CPU-only: keep every op off the (possibly present) Metal backend.
            cp.offload_kqv = false
            cp.op_offload = false
            cp.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_DISABLED
        }
        guard let c = llama_init_from_model(m, cp) else {
            llama_model_free(m)
            throw AsomEngineError.native("llama_init_from_model failed")
        }
        model = m
        ctx = c
        vocab = llama_model_get_vocab(m)
        self.nBatch = nBatch
        self.nCtx = nCtx
        nCtxTrain = llama_model_n_ctx_train(m)
        return LoadResult(vocabSize: Int(llama_vocab_n_tokens(vocab)))
    }

    func unload() {
        if let c = ctx { llama_free(c) }
        if let m = model { llama_model_free(m) }
        ctx = nil
        model = nil
        vocab = nil
        nCtx = 0
    }

    // MARK: text <-> tokens

    func tokenize(_ text: String, addSpecial: Bool, parseSpecial: Bool) throws -> [Int32] {
        guard let vocab = vocab else { throw AsomEngineError.modelAbsent }
        let length = Int32(text.utf8.count)
        var out = [Int32](repeating: 0, count: Int(length) + 16)
        func attempt() -> Int32 {
            text.withCString { c in
                out.withUnsafeMutableBufferPointer { buf in
                    llama_tokenize(vocab, c, length, buf.baseAddress, Int32(buf.count), addSpecial, parseSpecial)
                }
            }
        }
        var n = attempt()
        if n < 0 {
            if n == Int32.min { throw AsomEngineError.native("tokenize: result too large") }
            out = [Int32](repeating: 0, count: Int(-n))
            n = attempt()
        }
        if n < 0 { throw AsomEngineError.native("llama_tokenize failed (\(n))") }
        return Array(out.prefix(Int(n)))
    }

    /// Embedded chat template via llama_chat_apply_template, else the role-prefixed join.
    func renderChat(_ messages: [ChatMessage]) throws -> (text: String, usedTemplate: Bool) {
        guard let model = model else { throw AsomEngineError.modelAbsent }
        guard !messages.isEmpty, let tmpl = llama_model_chat_template(model, nil) else {
            return (ChatFallback.render(messages), false)
        }
        var roles: [UnsafeMutablePointer<CChar>] = []
        var contents: [UnsafeMutablePointer<CChar>] = []
        defer {
            roles.forEach { free($0) }
            contents.forEach { free($0) }
        }
        var total = 0
        for m in messages {
            roles.append(strdup(m.role))
            contents.append(strdup(m.content))
            total += m.role.utf8.count + m.content.utf8.count
        }
        let cmsgs: [llama_chat_message] = (0..<messages.count).map { i in
            llama_chat_message(role: UnsafePointer(roles[i]), content: UnsafePointer(contents[i]))
        }
        var cap = total * 2 + 512
        var buf = [CChar](repeating: 0, count: cap)
        var r = llama_chat_apply_template(tmpl, cmsgs, cmsgs.count, true, &buf, Int32(cap))
        if r > Int32(cap) {
            cap = Int(r) + 1
            buf = [CChar](repeating: 0, count: cap)
            r = llama_chat_apply_template(tmpl, cmsgs, cmsgs.count, true, &buf, Int32(cap))
        }
        if r < 0 { return (ChatFallback.render(messages), false) }
        let bytes = buf.prefix(Int(r)).map { UInt8(bitPattern: $0) }
        return (String(decoding: bytes, as: UTF8.self), true)
    }

    private func pieceBytes(_ token: Int32) -> [UInt8] {
        var buf = [CChar](repeating: 0, count: 64)
        var n = llama_token_to_piece(vocab, token, &buf, Int32(buf.count), 0, false)
        if n < 0 {
            buf = [CChar](repeating: 0, count: Int(-n))
            n = llama_token_to_piece(vocab, token, &buf, Int32(buf.count), 0, false)
        }
        return buf.prefix(Int(max(n, 0))).map { UInt8(bitPattern: $0) }
    }

    // MARK: generation

    /// Prefill in nBatch chunks, then sample until EOG, maxNew tokens, onBytes returning false, or cancel.
    /// Returns the number of generated tokens. Throws .cancelled when the job's flag was raised.
    func generate(tokens: [Int32], maxNew: Int, params: GenParams, job: JobState, onBytes: ([UInt8]) -> Bool) throws -> Int {
        guard let ctx = ctx, let vocab = vocab else { throw AsomEngineError.modelAbsent }
        llama_memory_clear(llama_get_memory(ctx), true)

        llama_set_abort_callback(ctx, asomAbortCallback, Unmanaged.passUnretained(job).toOpaque())
        defer { llama_set_abort_callback(ctx, nil, nil) }

        guard let chain = llama_sampler_chain_init(llama_sampler_chain_default_params()) else {
            throw AsomEngineError.native("llama_sampler_chain_init failed")
        }
        defer { llama_sampler_free(chain) }
        if params.temperature <= 0 {
            llama_sampler_chain_add(chain, llama_sampler_init_greedy())
        } else {
            if params.topP < 1 { llama_sampler_chain_add(chain, llama_sampler_init_top_p(Float(params.topP), 1)) }
            llama_sampler_chain_add(chain, llama_sampler_init_temp(Float(params.temperature)))
            llama_sampler_chain_add(chain, llama_sampler_init_dist(params.seed ?? UInt32(0xFFFF_FFFF)))
        }

        // Prefill, in chunks so the flag is also checked between chunks (the abort callback covers inside a chunk).
        var prompt = tokens
        var i = 0
        while i < prompt.count {
            if job.isCancelled { throw AsomEngineError.cancelled }
            let n = min(Int(nBatch), prompt.count - i)
            let rc: Int32 = prompt.withUnsafeMutableBufferPointer { buf in
                llama_decode(ctx, llama_batch_get_one(buf.baseAddress! + i, Int32(n)))
            }
            if rc == 2 || job.isCancelled { throw AsomEngineError.cancelled }
            if rc != 0 { throw AsomEngineError.native("llama_decode (prefill) returned \(rc)") }
            i += n
        }

        var generated = 0
        while generated < maxNew {
            if job.isCancelled { throw AsomEngineError.cancelled }
            let token = llama_sampler_sample(chain, ctx, -1)
            if llama_vocab_is_eog(vocab, token) { break }
            generated += 1
            if !onBytes(pieceBytes(token)) { break }
            if generated >= maxNew { break }
            var next = [token]
            let rc: Int32 = next.withUnsafeMutableBufferPointer { buf in
                llama_decode(ctx, llama_batch_get_one(buf.baseAddress!, 1))
            }
            if rc == 2 || job.isCancelled { throw AsomEngineError.cancelled }
            if rc != 0 { throw AsomEngineError.native("llama_decode returned \(rc)") }
        }
        return generated
    }

    // MARK: perplexity input

    func nll(text: String) throws -> Double {
        guard let ctx = ctx, let vocab = vocab else { throw AsomEngineError.modelAbsent }
        let tokens = try tokenize(text, addSpecial: true, parseSpecial: false)
        guard tokens.count >= 2 else { throw AsomEngineError.native("nll: text is shorter than 2 tokens") }
        let nVocab = Int(llama_vocab_n_tokens(vocab))
        let window = max(2, min(Int(nCtx), Int(nCtxTrain > 0 ? nCtxTrain : nCtx), Int(nBatch)))

        var sum = 0.0
        var count = 0
        var start = 0
        while start < tokens.count - 1 {
            let m = min(window, tokens.count - start)
            if m < 2 { break }
            llama_memory_clear(llama_get_memory(ctx), true)
            var batch = llama_batch_init(Int32(m), 0, 1)
            defer { llama_batch_free(batch) }
            for k in 0..<m {
                batch.token[k] = tokens[start + k]
                batch.pos[k] = Int32(k)
                batch.n_seq_id[k] = 1
                batch.seq_id[k]![0] = 0
                batch.logits[k] = 1
            }
            batch.n_tokens = Int32(m)
            let rc = llama_decode(ctx, batch)
            if rc != 0 { throw AsomEngineError.native("llama_decode (nll) returned \(rc)") }
            for k in 0..<(m - 1) {
                guard let logits = llama_get_logits_ith(ctx, Int32(k)) else {
                    throw AsomEngineError.native("nll: no logits for position \(k)")
                }
                var maxLogit = -Double.infinity
                for v in 0..<nVocab { maxLogit = max(maxLogit, Double(logits[v])) }
                var acc = 0.0
                for v in 0..<nVocab { acc += exp(Double(logits[v]) - maxLogit) }
                let target = Int(tokens[start + k + 1])
                sum += (maxLogit + log(acc)) - Double(logits[target])
                count += 1
            }
            start += m
        }
        guard count > 0 else { throw AsomEngineError.native("nll: nothing scored") }
        return sum / Double(count)
    }
}

#endif
