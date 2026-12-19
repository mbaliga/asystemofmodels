import Foundation

/// Compile-time facts about the pinned engine (engine/llama.lock).
public enum AsomEngineBuild {
    public static let engineName = "llama.cpp"
    public static let engineTag = "b12650"
    public static let engineCommit = "dd53f70d089f8b57db9d9e4f44f3201a16668637"
}

public struct AsomEngineConfig: Sendable {
    /// nil = automatic (min(cores, 6); 2 on watchOS).
    public var nThreads: Int32?
    /// Logical and physical batch size for prefill chunks (also the upper bound of one nll window).
    public var nBatch: Int32
    /// Test hook: replaces the platform's available-memory reading in the RAM guard.
    public var availableMemoryOverride: UInt64?

    public init(nThreads: Int32? = nil, nBatch: Int32 = 512, availableMemoryOverride: UInt64? = nil) {
        self.nThreads = nThreads
        self.nBatch = nBatch
        self.availableMemoryOverride = availableMemoryOverride
    }
}

public struct ChatMessage: Sendable, Equatable {
    public var role: String
    public var content: String

    public init(role: String, content: String) {
        self.role = role
        self.content = content
    }
}

public struct GenParams: Sendable {
    /// nil = nCtx - promptTokens.
    public var maxTokens: Int?
    /// <= 0 selects greedy decoding.
    public var temperature: Double
    public var topP: Double
    /// nil = random seed (only used when temperature > 0).
    public var seed: UInt32?
    public var stop: [String]

    public init(maxTokens: Int? = nil, temperature: Double = 0.8, topP: Double = 0.95, seed: UInt32? = nil, stop: [String] = []) {
        self.maxTokens = maxTokens
        self.temperature = temperature
        self.topP = topP
        self.seed = seed
        self.stop = stop
    }
}

public enum AsomEngineError: Error, Sendable, Equatable {
    case engineAbsent
    case modelAbsent
    case modelOOM(needed: UInt64, available: UInt64)
    case contextOverflow(promptTokens: Int, nCtx: Int)
    case cancelled
    case native(String)
}

public struct EngineInfo: Sendable, Equatable {
    /// Always "llama.cpp".
    public let name: String
    /// The pinned llama.cpp commit when present, "absent" for the stub.
    public let engineCommit: String
    /// The COMPILED backend: "metal" (iOS device, macOS), "cpu" (simulators, watchOS) or "absent".
    /// The effective backend of a loaded model is EngineStats.backend (nGpuLayers 0 means "cpu").
    public let backend: String
    public let present: Bool
}

public struct EngineStats: Sendable, Equatable {
    public var loaded: Bool = false
    public var gpuSuspended: Bool = false
    public var backend: String = "absent"
    public var modelBytes: UInt64 = 0
    public var nCtx: Int = 0
    public var vocabSize: Int = 0
    public var lastPromptTokens: Int = 0
    public var lastGeneratedTokens: Int = 0
    public var lastTimeToFirstTokenMs: Double = 0
    public var lastTokensPerSecond: Double = 0
    public var totalGeneratedTokens: Int = 0

    public init() {}
}
