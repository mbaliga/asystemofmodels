import CryptoKit
import XCTest
@testable import AsomEngine

/// Real-inference tests. Models arrive as file paths in environment variables (CI: scripts/fetch_ci_model.sh,
/// then TEST_RUNNER_ASOM_MODEL_* for xcodebuild, plain ASOM_MODEL_* for swift test):
///
///   ASOM_MODEL_STORIES260K  stories260K.gguf          (1,185,376 B, kv 640 B/token)
///   ASOM_MODEL_STORIES15M   stories15M-q4_0.gguf      (19,077,344 B, kv 6912 B/token)
///   ASOM_MODEL_INSTRUCT     SmolLM2-360M-Instruct Q8  (386,404,992 B, kv 40960 B/token)
///
/// ASOM_CONFORMANCE_PROFILE selects what a lane must run: "full" (default: macOS host), "mobile"
/// (iPhone/iPad simulators: no instruct model), "watch" (Apple Watch simulator: stories260k, C1-C3 only).
/// A model the profile requires but the environment does not supply is a FAILURE, never a skip.
final class ConformanceTests: XCTestCase {
    struct ModelMissing: Error, CustomStringConvertible {
        let key: String
        var description: String { "required model env \(key) is unset or the file does not exist" }
    }

    enum Model {
        case stories260k, stories15m, instruct

        var key: String {
            switch self {
            case .stories260k: return "ASOM_MODEL_STORIES260K"
            case .stories15m: return "ASOM_MODEL_STORIES15M"
            case .instruct: return "ASOM_MODEL_INSTRUCT"
            }
        }

        // From fixtures/catalogue.starter.v1.json.
        var kvBytesPerToken: UInt64 {
            switch self {
            case .stories260k: return 640
            case .stories15m: return 6912
            case .instruct: return 40960
            }
        }
    }

    static var profile: String { ProcessInfo.processInfo.environment["ASOM_CONFORMANCE_PROFILE"] ?? "full" }
    static var gpuLayers: Int32 { Int32(ProcessInfo.processInfo.environment["ASOM_GPU_LAYERS"] ?? "0") ?? 0 }

    func path(_ m: Model) throws -> URL {
        guard let p = ProcessInfo.processInfo.environment[m.key], FileManager.default.fileExists(atPath: p) else {
            XCTFail("MISSING MODEL: \(m.key) is unset or the file does not exist (profile \(Self.profile))")
            throw ModelMissing(key: m.key)
        }
        return URL(fileURLWithPath: p)
    }

    func engine(_ m: Model, nCtx: Int32) async throws -> AsomLlama {
        let url = try path(m)
        let e = AsomLlama(config: AsomEngineConfig())
        let bytes = (try FileManager.default.attributesOfItem(atPath: url.path)[.size] as? NSNumber)?.uint64Value ?? 0
        try await e.load(path: url, bytes: bytes, kvBytesPerToken: m.kvBytesPerToken, nCtx: nCtx, nGpuLayers: Self.gpuLayers)
        return e
    }

    func report(_ results: [CheckResult], _ label: String) {
        for r in results { print("CONFORMANCE \(label) \(r.id) \(r.status.rawValue) \(r.millis)ms \(r.detail)") }
    }

    func assertNoFailure(_ results: [CheckResult], file: StaticString = #filePath, line: UInt = #line) {
        let bad = results.filter { $0.status == .fail || $0.status == .absent }
        XCTAssertTrue(bad.isEmpty, "failed checks: \(bad)", file: file, line: line)
    }

    func assertPass(_ id: String, in results: [CheckResult], file: StaticString = #filePath, line: UInt = #line) {
        guard let r = results.first(where: { $0.id == id }) else { return XCTFail("no result for \(id)", file: file, line: line) }
        XCTAssertEqual(r.status, .pass, "\(id): \(r.detail)", file: file, line: line)
    }

    // MARK: tests

    func testEnginePresentAndPinned() async throws {
        let e = AsomLlama(config: AsomEngineConfig())
        XCTAssertTrue(e.info.present, "the real engine must be linked in this lane (a stub here means the xcframework was not resolved)")
        XCTAssertEqual(e.info.name, "llama.cpp")
        XCTAssertEqual(e.info.engineCommit, "dd53f70d089f8b57db9d9e4f44f3201a16668637")
        XCTAssertTrue(["metal", "cpu"].contains(e.info.backend), e.info.backend)
    }

    func testSampleIsPinned() throws {
        let data = try Self.sampleData()
        let digest = SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
        XCTAssertEqual(digest, "439c703c6877e2ff8643713ce546018f18522584e184dad1e5a64379db762a60")
        XCTAssertGreaterThan(data.count, 1900)
        XCTAssertLessThan(data.count, 2100)
    }

    static func sampleData() throws -> Data {
        guard let url = Bundle.module.url(forResource: "public_domain_sample", withExtension: "txt", subdirectory: "Resources") else {
            throw ModelMissing(key: "Resources/public_domain_sample.txt")
        }
        return try Data(contentsOf: url)
    }

    /// C1, C2, C3, C4a, C5 (second engine at nCtx 128), C7 and NLL on stories260k.
    func testConformanceStories260k() async throws {
        if Self.profile == "watch" { return try await testWatchProfile() }
        let e = try await engine(.stories260k, nCtx: 2048)
        let small = try await engine(.stories260k, nCtx: 128)
        let sample = String(decoding: try Self.sampleData(), as: UTF8.self)
        let results = await EngineConformance.run(engine: e, options: ConformanceOptions(overflowEngine: small, nllText: sample))
        report(results, "stories260k")
        assertNoFailure(results)
        for id in ["C1", "C2", "C3", "C4a", "C5", "C7", "NLL"] { assertPass(id, in: results) }
    }

    /// C4b: cancel a long prefill with stories15m (nCtx 2048, "w1 w2 ... w500", 1894 tokens with the stories15m tokenizer measured at the pin).
    func testPrefillCancelStories15m() async throws {
        if Self.profile == "watch" { throw XCTSkip("profile watch runs stories260k C1-C3 only") }
        let e = try await engine(.stories15m, nCtx: 2048)
        let long = (1...500).map { "w\($0)" }.joined(separator: " ")
        let results = await EngineConformance.run(engine: e, options: ConformanceOptions(longPrompt: long))
        report(results, "stories15m")
        assertNoFailure(results)
        for id in ["C1", "C2", "C3", "C4a", "C4b", "C7"] { assertPass(id, in: results) }
        print("CONFORMANCE stories15m detail \(await e.stats())")
    }

    /// C6 needs an instruction-tuned model: macOS host lane only (profile full).
    func testInstructC6() async throws {
        guard Self.profile == "full" else { throw XCTSkip("profile \(Self.profile) does not include the instruct model") }
        let e = try await engine(.instruct, nCtx: 2048)
        let results = await EngineConformance.run(engine: e, options: ConformanceOptions(instruct: true))
        report(results, "smollm2-360m-instruct")
        assertNoFailure(results)
        assertPass("C6", in: results)
    }

    func testWatchProfile() async throws {
        let e = try await engine(.stories260k, nCtx: 512)
        let results = await EngineConformance.run(engine: e, options: ConformanceOptions(only: ["C2", "C3"]))
        report(results, "watch-stories260k")
        for id in ["C1", "C2", "C3"] { assertPass(id, in: results) }
    }

    func testRamGuardAndAbsentModel() async throws {
        if Self.profile == "watch" { throw XCTSkip("profile watch") }
        let url = try path(.stories260k)
        let tiny = AsomLlama(config: AsomEngineConfig(availableMemoryOverride: 100 * RamRule.mib))
        do {
            try await tiny.load(path: url, bytes: 1_185_376, kvBytesPerToken: 640, nCtx: 2048, nGpuLayers: 0)
            XCTFail("expected modelOOM")
        } catch let e as AsomEngineError {
            XCTAssertEqual(e, .modelOOM(needed: RamRule.need(bytes: 1_185_376, kvBytesPerToken: 640, nCtx: 2048), available: 100 * RamRule.mib))
        }
        let e = AsomLlama(config: AsomEngineConfig())
        do {
            try await e.load(path: URL(fileURLWithPath: "/nonexistent/model.gguf"), bytes: 1, kvBytesPerToken: 1, nCtx: 128, nGpuLayers: 0)
            XCTFail("expected modelAbsent")
        } catch let err as AsomEngineError {
            XCTAssertEqual(err, .modelAbsent)
        }
        // generate before load: the stream finishes with modelAbsent.
        do {
            for try await _ in await e.generate(prompt: "hi", params: GenParams(maxTokens: 4)) {}
            XCTFail("expected modelAbsent from the stream")
        } catch let err as AsomEngineError {
            XCTAssertEqual(err, .modelAbsent)
        }
    }

    /// stop strings and unload/reload on the real engine.
    func testStopStringAndUnload() async throws {
        if Self.profile == "watch" { throw XCTSkip("profile watch") }
        let e = try await engine(.stories260k, nCtx: 512)
        var plain = ""
        for try await p in await e.generate(prompt: "Once upon a time", params: GenParams(maxTokens: 64, temperature: 0, topP: 1, seed: 1)) { plain += p }
        XCTAssertGreaterThan(plain.count, 14, "need a reply long enough to cut")
        let stopAt = String(plain.dropFirst(10).prefix(3))
        var stopped = ""
        for try await p in await e.generate(prompt: "Once upon a time", params: GenParams(maxTokens: 64, temperature: 0, topP: 1, seed: 1, stop: [stopAt])) { stopped += p }
        XCTAssertFalse(stopped.contains(stopAt), "stop string must not be emitted")
        XCTAssertTrue(plain.hasPrefix(stopped), "output before the stop string equals the unstopped output")
        await e.unload()
        let after = await e.stats()
        XCTAssertFalse(after.loaded)
    }

    /// Informational Metal run: only when ASOM_GPU_LAYERS > 0 (the CI step is continue-on-error).
    func testMetalInformational() async throws {
        guard Self.gpuLayers > 0 else { throw XCTSkip("ASOM_GPU_LAYERS not set: CPU lane") }
        let e = try await engine(.stories260k, nCtx: 512)
        let s = await e.stats()
        print("METAL informational: compiled=\(e.info.backend) effective=\(s.backend)")
        let results = await EngineConformance.run(engine: e, options: ConformanceOptions())
        report(results, "metal-stories260k")
        assertPass("C2", in: results)
    }
}
