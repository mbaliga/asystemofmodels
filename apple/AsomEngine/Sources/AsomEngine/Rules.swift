import Foundation
#if os(iOS) || os(watchOS) || os(tvOS) || os(visionOS)
import os
#endif

/// The one RAM rule. Twin of core/catalogue RamRule.kt:
/// need = weights bytes + nCtx * kvBytesPerToken (f16 KV cache) + 300 MiB runtime overhead.
public enum RamRule {
    public static let mib: UInt64 = 1 << 20
    public static let overheadBytes: UInt64 = 300 * mib

    public static func need(bytes: UInt64, kvBytesPerToken: UInt64, nCtx: Int32) -> UInt64 {
        bytes &+ UInt64(max(nCtx, 0)) &* kvBytesPerToken &+ overheadBytes
    }

    /// The catalogue states minRamBytes rounded up to a whole MiB (Kotlin RamRule.roundUpToMiB).
    public static func roundUpToMiB(_ value: UInt64) -> UInt64 {
        (value + mib - 1) / mib * mib
    }

    /// iOS/watchOS: os_proc_available_memory() (the per-app jetsam headroom). macOS: ProcessInfo physical memory.
    /// A zero reading (seen as a possibility in simulators) falls back to the physical memory of the host.
    public static func availableBytes() -> UInt64 {
        #if os(iOS) || os(watchOS) || os(tvOS) || os(visionOS)
        let v = os_proc_available_memory()
        if v > 0 { return UInt64(v) }
        #endif
        return ProcessInfo.processInfo.physicalMemory
    }
}

/// Twin of the Kotlin overflow rule: CONTEXT_OVERFLOW iff promptTokens >= nCtx, or maxTokens is given and
/// promptTokens + maxTokens > nCtx. The check runs before decode; there is no silent truncation.
enum OverflowRule {
    /// Returns the number of tokens that may be generated.
    static func check(promptTokens: Int, maxTokens: Int?, nCtx: Int) throws -> Int {
        if promptTokens >= nCtx {
            throw AsomEngineError.contextOverflow(promptTokens: promptTokens, nCtx: nCtx)
        }
        if let m = maxTokens {
            let want = max(m, 0)
            if promptTokens + want > nCtx {
                throw AsomEngineError.contextOverflow(promptTokens: promptTokens, nCtx: nCtx)
            }
            return want
        }
        return nCtx - promptTokens
    }
}

/// Used when the model embeds no chat template (or the template is unsupported):
/// every message becomes "<role>: <content>\n", followed by "assistant:".
enum ChatFallback {
    static func render(_ messages: [ChatMessage]) -> String {
        messages.map { "\($0.role): \($0.content)\n" }.joined() + "assistant:"
    }
}

/// Re-assembles token pieces (raw bytes, which may split a UTF-8 sequence) into valid text.
struct Utf8Assembler {
    private var pending: [UInt8] = []

    mutating func append(_ bytes: [UInt8]) -> String {
        pending.append(contentsOf: bytes)
        let cut = Utf8Assembler.completePrefixLength(pending)
        if cut == 0 { return "" }
        let s = String(decoding: pending[0..<cut], as: UTF8.self)
        pending.removeFirst(cut)
        return s
    }

    mutating func flush() -> String {
        defer { pending.removeAll() }
        return pending.isEmpty ? "" : String(decoding: pending, as: UTF8.self)
    }

    /// Length of the longest prefix that does not end inside a multi-byte sequence.
    static func completePrefixLength(_ b: [UInt8]) -> Int {
        let n = b.count
        var i = n - 1
        var back = 0
        while i >= 0 && back < 4 {
            let c = b[i]
            if c & 0xC0 == 0x80 {          // continuation byte: keep looking for its lead byte
                i -= 1
                back += 1
                continue
            }
            let need: Int = c < 0x80 ? 1 : (c >= 0xF0 ? 4 : (c >= 0xE0 ? 3 : (c >= 0xC0 ? 2 : 1)))
            return (n - i) >= need ? n : i
        }
        return n                            // only stray continuation bytes: let decoding substitute them
    }
}

/// Holds back the last (longest stop - 1) characters so a stop string split across pieces is never emitted.
struct StopMatcher {
    private let stops: [String]
    private let hold: Int
    private var held = ""

    init(stops: [String]) {
        self.stops = stops.filter { !$0.isEmpty }
        self.hold = max(0, (self.stops.map { $0.count }.max() ?? 1) - 1)
    }

    mutating func push(_ piece: String) -> (emit: String, stopped: Bool) {
        held += piece
        if stops.isEmpty {
            let e = held
            held = ""
            return (e, false)
        }
        var best: String.Index?
        for s in stops {
            if let r = held.range(of: s), best == nil || r.lowerBound < best! { best = r.lowerBound }
        }
        if let b = best {
            let e = String(held[..<b])
            held = ""
            return (e, true)
        }
        let keep = min(hold, held.count)
        let cut = held.index(held.endIndex, offsetBy: -keep)
        let e = String(held[..<cut])
        held = String(held[cut...])
        return (e, false)
    }

    mutating func flush() -> String {
        defer { held = "" }
        return held
    }
}

/// Cooperative cancel flag of one request. Read from the ggml abort callback on compute threads.
final class JobState: @unchecked Sendable {
    private let lock = NSLock()
    private var cancelledFlag = false

    var isCancelled: Bool {
        lock.lock()
        defer { lock.unlock() }
        return cancelledFlag
    }

    func cancel() {
        lock.lock()
        cancelledFlag = true
        lock.unlock()
    }
}

final class JobRegistry: @unchecked Sendable {
    private let lock = NSLock()
    private var live: [ObjectIdentifier: JobState] = [:]

    func add(_ j: JobState) {
        lock.lock()
        live[ObjectIdentifier(j)] = j
        lock.unlock()
    }

    func remove(_ j: JobState) {
        lock.lock()
        live[ObjectIdentifier(j)] = nil
        lock.unlock()
    }

    func cancelAll() {
        lock.lock()
        let all = Array(live.values)
        lock.unlock()
        for j in all { j.cancel() }
    }
}

final class StatsBox: @unchecked Sendable {
    private let lock = NSLock()
    private var value = EngineStats()

    func read() -> EngineStats {
        lock.lock()
        defer { lock.unlock() }
        return value
    }

    func update(_ body: (inout EngineStats) -> Void) {
        lock.lock()
        body(&value)
        lock.unlock()
    }
}
