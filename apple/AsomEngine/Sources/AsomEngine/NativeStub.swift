import Foundation

// STUB: compiled when the native artifact for this platform is absent (Artifacts/ missing, or
// ASOM_ENGINE_FORCE_STUB=1). Same internal surface as NativeLlama.swift; everything throws engineAbsent.
#if !((os(watchOS) && canImport(LlamaWatch)) || (!os(watchOS) && canImport(llama)))

final class NativeEngine: @unchecked Sendable {
    static let present = false
    static let compiledBackend = "absent"

    struct LoadResult {
        var vocabSize: Int
    }

    var isLoaded: Bool { false }
    var nCtx: Int32 { 0 }

    func locked<T>(_ body: () throws -> T) rethrows -> T { try body() }

    func load(path: String, nCtx: Int32, nGpuLayers: Int32, nThreads: Int32?, nBatch: Int32) throws -> LoadResult {
        throw AsomEngineError.engineAbsent
    }

    func unload() {}

    func tokenize(_ text: String, addSpecial: Bool, parseSpecial: Bool) throws -> [Int32] {
        throw AsomEngineError.engineAbsent
    }

    func renderChat(_ messages: [ChatMessage]) throws -> (text: String, usedTemplate: Bool) {
        throw AsomEngineError.engineAbsent
    }

    func generate(tokens: [Int32], maxNew: Int, params: GenParams, job: JobState, onBytes: ([UInt8]) -> Bool) throws -> Int {
        throw AsomEngineError.engineAbsent
    }

    func nll(text: String) throws -> Double {
        throw AsomEngineError.engineAbsent
    }
}

#endif
