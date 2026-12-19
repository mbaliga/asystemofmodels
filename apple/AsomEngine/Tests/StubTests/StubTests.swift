import XCTest
import AsomEngine

/// Runs in the stub lane: no Artifacts/, or ASOM_ENGINE_FORCE_STUB=1 at manifest time.
/// With the real engine linked and no force flag these tests are not applicable and say so.
final class StubTests: XCTestCase {
    private var forced: Bool { ProcessInfo.processInfo.environment["ASOM_ENGINE_FORCE_STUB"] == "1" }

    private func requireStub() throws {
        let e = AsomLlama(config: AsomEngineConfig())
        if e.info.present {
            XCTAssertFalse(forced, "ASOM_ENGINE_FORCE_STUB=1 but the real engine is linked: the manifest did not drop the binary targets")
            throw XCTSkip("real engine linked and stub not forced: StubTests do not apply")
        }
    }

    func testInfoIsAbsent() throws {
        try requireStub()
        let e = AsomLlama(config: AsomEngineConfig())
        XCTAssertEqual(e.info.backend, "absent")
        XCTAssertFalse(e.info.present)
        XCTAssertEqual(e.info.name, "llama.cpp")
    }

    func testLoadThrowsEngineAbsent() async throws {
        try requireStub()
        let e = AsomLlama(config: AsomEngineConfig())
        do {
            try await e.load(path: URL(fileURLWithPath: "/tmp/x.gguf"), bytes: 1, kvBytesPerToken: 1, nCtx: 128, nGpuLayers: 0)
            XCTFail("load must throw")
        } catch let err as AsomEngineError {
            XCTAssertEqual(err, .engineAbsent)
        }
    }

    func testGenerateAndChatFinishWithEngineAbsent() async throws {
        try requireStub()
        let e = AsomLlama(config: AsomEngineConfig())
        do {
            for try await _ in await e.generate(prompt: "hi", params: GenParams()) {}
            XCTFail("generate must throw")
        } catch let err as AsomEngineError {
            XCTAssertEqual(err, .engineAbsent)
        }
        do {
            for try await _ in await e.chat(messages: [ChatMessage(role: "user", content: "hi")], params: GenParams()) {}
            XCTFail("chat must throw")
        } catch let err as AsomEngineError {
            XCTAssertEqual(err, .engineAbsent)
        }
        do {
            _ = try await e.nll(text: "hello world")
            XCTFail("nll must throw")
        } catch let err as AsomEngineError {
            XCTAssertEqual(err, .engineAbsent)
        }
    }

    func testStubLifecycleCallsAreHarmless() async throws {
        try requireStub()
        let e = AsomLlama(config: AsomEngineConfig())
        await e.cancel()
        await e.suspendGPU()
        await e.unload()
        let s = await e.stats()
        XCTAssertFalse(s.loaded)
    }

    func testConformanceReportsAbsent() async throws {
        try requireStub()
        let e = AsomLlama(config: AsomEngineConfig())
        let r = await EngineConformance.run(engine: e)
        XCTAssertEqual(r.map { $0.id }, EngineConformance.allIds)
        XCTAssertTrue(r.allSatisfy { $0.status == .absent }, "\(r)")
    }
}
