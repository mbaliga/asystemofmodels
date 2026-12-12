import XCTest
@testable import AsomEngine

/// Pure logic, identical with or without the native engine (the stub lane runs these too).
final class LogicTests: XCTestCase {
    // RamRule: twin of core/catalogue RamRule.kt
    func testRamRuleMatchesKotlinFormula() {
        let mib: UInt64 = 1 << 20
        XCTAssertEqual(RamRule.overheadBytes, 300 * mib)
        // stories260k at the catalogue nCtx: 1,185,376 + 2048*640 + 300 MiB = 317,068,896;
        // rounded up to a MiB it is the fixture minRamBytes 317,718,528
        XCTAssertEqual(RamRule.need(bytes: 1_185_376, kvBytesPerToken: 640, nCtx: 2048), 317_068_896)
        XCTAssertEqual(RamRule.roundUpToMiB(317_068_896), 317_718_528)
        // stories15m: 19,077,344 + 2048*6912 + 300 MiB = 347,805,920 -> fixture minRamBytes 348,127,232
        XCTAssertEqual(RamRule.need(bytes: 19_077_344, kvBytesPerToken: 6912, nCtx: 2048), 347_805_920)
        XCTAssertEqual(RamRule.roundUpToMiB(347_805_920), 348_127_232)
        // smollm2-135m q4km at the watch nCtx 1024: 105,454,432 + 1024*23040 + 300 MiB
        XCTAssertEqual(RamRule.need(bytes: 105_454_432, kvBytesPerToken: 23040, nCtx: 1024), 105_454_432 + 1024 * 23040 + 300 * mib)
        XCTAssertEqual(RamRule.need(bytes: 10, kvBytesPerToken: 5, nCtx: -3), 10 + 300 * mib)
    }

    // OverflowRule: identical to the Kotlin rule
    func testOverflowRule() throws {
        XCTAssertEqual(try OverflowRule.check(promptTokens: 10, maxTokens: nil, nCtx: 128), 118)
        XCTAssertEqual(try OverflowRule.check(promptTokens: 10, maxTokens: 118, nCtx: 128), 118)
        XCTAssertThrowsError(try OverflowRule.check(promptTokens: 10, maxTokens: 119, nCtx: 128)) {
            XCTAssertEqual($0 as? AsomEngineError, .contextOverflow(promptTokens: 10, nCtx: 128))
        }
        XCTAssertThrowsError(try OverflowRule.check(promptTokens: 128, maxTokens: nil, nCtx: 128))
        XCTAssertThrowsError(try OverflowRule.check(promptTokens: 200, maxTokens: 1, nCtx: 128))
        XCTAssertThrowsError(try OverflowRule.check(promptTokens: 10, maxTokens: 100_000, nCtx: 128))
        XCTAssertEqual(try OverflowRule.check(promptTokens: 127, maxTokens: nil, nCtx: 128), 1)
        XCTAssertEqual(try OverflowRule.check(promptTokens: 5, maxTokens: 0, nCtx: 128), 0)
    }

    func testChatFallbackJoin() {
        let out = ChatFallback.render([ChatMessage(role: "system", content: "Be brief."), ChatMessage(role: "user", content: "Hi")])
        XCTAssertEqual(out, "system: Be brief.\nuser: Hi\nassistant:")
        XCTAssertEqual(ChatFallback.render([]), "assistant:")
    }

    func testUtf8AssemblerHoldsSplitSequences() {
        var a = Utf8Assembler()
        let euro = Array("€".utf8)            // E2 82 AC
        XCTAssertEqual(a.append([0x61] + [euro[0]]), "a")
        XCTAssertEqual(a.append([euro[1]]), "")
        XCTAssertEqual(a.append([euro[2], 0x62]), "€b")
        XCTAssertEqual(a.flush(), "")
        var b = Utf8Assembler()
        XCTAssertEqual(b.append([euro[0], euro[1]]), "")
        XCTAssertEqual(b.flush(), "\u{FFFD}")   // an unfinished sequence is flushed as a replacement character
        var c = Utf8Assembler()
        let smile = Array("😀".utf8)           // F0 9F 98 80
        XCTAssertEqual(c.append(Array(smile[0..<3])), "")
        XCTAssertEqual(c.append([smile[3]]), "😀")
    }

    func testStopMatcherHoldsBackAndCuts() {
        var m = StopMatcher(stops: ["END"])
        var out = ""
        var stopped = false
        for piece in ["ab", "cE", "N", "Dxyz"] {
            let r = m.push(piece)
            out += r.emit
            if r.stopped { stopped = true; break }
        }
        XCTAssertTrue(stopped)
        XCTAssertEqual(out, "abc")
        var n = StopMatcher(stops: ["END"])
        var o2 = n.push("hello").emit
        o2 += n.flush()
        XCTAssertEqual(o2, "hello")
        var none = StopMatcher(stops: [])
        XCTAssertEqual(none.push("x").emit, "x")
    }

    func testGenParamsDefaultsAndJobState() {
        let p = GenParams()
        XCTAssertNil(p.maxTokens)
        XCTAssertNil(p.seed)
        XCTAssertTrue(p.stop.isEmpty)
        let j = JobState()
        XCTAssertFalse(j.isCancelled)
        let reg = JobRegistry()
        reg.add(j)
        reg.cancelAll()
        XCTAssertTrue(j.isCancelled)
    }

    func testBuildConstants() {
        XCTAssertEqual(AsomEngineBuild.engineCommit.count, 40)
        XCTAssertEqual(AsomEngineBuild.engineTag, "b12650")
    }
}
