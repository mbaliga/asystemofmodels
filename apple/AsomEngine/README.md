# AsomEngine (S2, package `s2-apple-engine`)

The on-device llama.cpp engine for iOS, iPadOS, macOS and watchOS, as a **separate SwiftPM package** (`apple/AsomEngine`,
not the I0 lane `apple/Package.swift`). The watchOS build lives here rather than in `apple/AsomEngineWatch`
(deviation D-S2-4).

**Status: UNVERIFIED.** The authoring container has no Swift, Xcode or Apple SDK. Everything Swift/CMake-for-Apple
here was written and reviewed but never compiled; the first proof is `.github/workflows/apple-engine.yml`. What *did*
run where it was written: `bash -n` on every script, the three Python helper self-tests, `fetch_llama.py` at the pin,
`fetch_ci_model.sh` against the pinned URL, and a C re-implementation of the nll / greedy / abort-callback logic
against the pinned llama.cpp on Linux (see "What was checked without Apple tools").

## Layout

| Path | Purpose |
|---|---|
| `Package.swift` | tools 6.0; iOS 17, macOS 14, watchOS 10. Binary targets are optional at manifest time (see Stub). |
| `Sources/AsomEngine/` | `Types.swift`, `Rules.swift` (RamRule, overflow rule, chat fallback, UTF-8 and stop handling), `AsomLlama.swift` (the actor), `NativeLlama.swift` (real), `NativeStub.swift` (stub), `EngineConformance.swift` (Swift twin) |
| `Tests/LogicTests` | pure logic; runs everywhere including the stub lane |
| `Tests/StubTests` | asserts `engineAbsent` when the stub is linked |
| `Tests/AsomEngineTests` | real inference: conformance, nll, RAM guard, stop strings; `Resources/public_domain_sample.txt` |
| `scripts/build_xcframework.sh` | fetch pin, run the pin's `build-xcframework.sh ios-sim ios-device macos`, verify options, check symbols, write manifest |
| `scripts/build_watch.sh`, `cmake/watchos.toolchain.cmake` | spike S2-W1: CPU-only watchOS slices, `LlamaWatch.xcframework` |
| `scripts/fetch_ci_model.sh` | the exact URL from `fixtures/catalogue.starter.v1.json`, sha256-checked, cached by sha |
| `scripts/verify_cmake_cache.sh`, `make_manifest.py`, `evidence.py`, `pick_sim.py` | CI helpers (own copies; nothing imported from `apple/App/ci`) |

`Artifacts/` (xcframeworks, manifests), `build/` (the fetched llama.cpp tree) and `*.gguf` are gitignored. No llama.cpp
source, no binary and no model file is ever committed; the repo carries only `engine/llama.lock`.

## The engine pin

`engine/llama.lock`: tag `b12650`, commit `dd53f70d089f8b57db9d9e4f44f3201a16668637`, tree
`5fedd2f857b34ae04017fca8b5b124fd10cf2b74`. `tools/engine/fetch_llama.py` verifies commit and tree (read-only fetch).
The engine makes **no network calls**: the builds pass the mandatory options of `tools/engine/README.md` and every
produced binary goes through `tools/engine/check_no_network_symbols.py`.

### What the pin's `build-xcframework.sh` does (read at the pin, not assumed)

* It takes build names as arguments; this package passes `ios-sim ios-device macos`.
* `LLAMA_BUILD_APP`, `LLAMA_BUILD_COMMON`, `LLAMA_BUILD_EXAMPLES`, `LLAMA_BUILD_TOOLS`, `LLAMA_BUILD_TESTS`,
  `LLAMA_BUILD_SERVER` are **assigned** `OFF` at the top of the script. They are *not* read from the environment (only
  `GGML_METAL_EMBED_LIBRARY` has a `${VAR:-default}`), so exporting `LLAMA_BUILD_*` would change nothing at this pin.
  `build_xcframework.sh` therefore **verifies** each build dir's `CMakeCache.txt` after the build and fails if any
  mandatory option is not `OFF` (`scripts/verify_cmake_cache.sh`). There is no environment override to fall back on.
* It passes `-DLLAMA_OPENSSL=OFF` on every build. `LLAMA_BUILD_UI` and `LLAMA_CONNECT` default OFF.
  `LLAMA_USE_PREBUILT_UI` defaults ON but only acts inside `ui/apps/chat`, which `LLAMA_BUILD_SERVER=OFF` excludes; its
  cached value, and `LLAMA_TOOLS_INSTALL`, are recorded in `Artifacts/build-options.txt`, and the verifier also fails
  if any `llama-server`, `llama-cli`, `llama-bench`, `llama-mtmd-cli` or `llama-connect` file exists in a build dir.
* It sets `LLAMA_BUILD_MTMD=ON` (a library, not a tool) and combines `libmtmd.a` into the framework. The no-network
  symbol check covers it; the Swift API does not use it.
* It builds Metal with the library embedded (`GGML_METAL_EMBED_LIBRARY=ON`), so no `.metallib` resource is needed.

## Stub behaviour

SwiftPM validates every `binaryTarget` path even under a platform condition, and S1's `apple-app.yml` never builds
artifacts. So `Package.swift` declares `binaryTarget("llama")` only if `Artifacts/llama.xcframework` exists and
`binaryTarget("LlamaWatch")` only if `Artifacts/LlamaWatch.xcframework` exists; `ASOM_ENGINE_FORCE_STUB=1` forces both
off. When the native module for the current platform is missing the `#else` branch compiles a **stub**: same API,
`info.present == false`, `info.backend == "absent"`, `load` throws `AsomEngineError.engineAbsent`, and the streams from
`generate`/`chat` finish with `engineAbsent`; `nll` throws too. `suspendGPU`, `cancel`, `unload`, `stats` are harmless.
Resolution is checked in CI three ways: no artifacts (stub), only `llama.xcframework` (watchOS stays stub), and both.
SwiftPM may cache the manifest: after adding or removing `Artifacts/` run `swift package reset`.

## Swift API (frozen; s2-apple-app codes against this)

```swift
public actor AsomLlama {
    public init(config: AsomEngineConfig)
    public nonisolated let info: EngineInfo
    public func load(path: URL, bytes: UInt64, kvBytesPerToken: UInt64, nCtx: Int32, nGpuLayers: Int32) throws
    public func generate(prompt: String, params: GenParams) -> AsyncThrowingStream<String, Error>
    public func chat(messages: [ChatMessage], params: GenParams) -> AsyncThrowingStream<String, Error>
    public func cancel()
    public func unload()
    public func stats() -> EngineStats
    public func nll(text: String) throws -> Double
    public func suspendGPU()
}

public struct GenParams: Sendable {            // maxTokens nil = nCtx - promptTokens
    public var maxTokens: Int?
    public var temperature: Double             // <= 0: greedy
    public var topP: Double
    public var seed: UInt32?                   // nil: random (temperature > 0 only)
    public var stop: [String]
    public init(maxTokens: Int? = nil, temperature: Double = 0.8, topP: Double = 0.95, seed: UInt32? = nil, stop: [String] = [])
}

public enum AsomEngineError: Error, Sendable, Equatable {
    case engineAbsent
    case modelAbsent
    case modelOOM(needed: UInt64, available: UInt64)
    case contextOverflow(promptTokens: Int, nCtx: Int)
    case cancelled
    case native(String)
}

public struct EngineInfo: Sendable, Equatable {  // name "llama.cpp", backend "metal" | "cpu" | "absent"
    public let name: String
    public let engineCommit: String              // the pinned commit when present, "absent" for the stub
    public let backend: String                   // the COMPILED backend; EngineStats.backend is the effective one
    public let present: Bool
}

public struct ChatMessage: Sendable, Equatable { public var role: String; public var content: String; public init(role: String, content: String) }
public struct AsomEngineConfig: Sendable { public var nThreads: Int32?; public var nBatch: Int32; public var availableMemoryOverride: UInt64?; public init(nThreads: Int32? = nil, nBatch: Int32 = 512, availableMemoryOverride: UInt64? = nil) }
public struct EngineStats: Sendable, Equatable { loaded, gpuSuspended, backend, modelBytes, nCtx, vocabSize, lastPromptTokens, lastGeneratedTokens, lastTimeToFirstTokenMs, lastTokensPerSecond, totalGeneratedTokens }
public enum RamRule { public static func need(bytes: UInt64, kvBytesPerToken: UInt64, nCtx: Int32) -> UInt64; public static func roundUpToMiB(_ v: UInt64) -> UInt64; public static func availableBytes() -> UInt64 }
```

`info` is a `let` initialised in `init` from compile-time constants (a mutable `nonisolated` stored property does not
compile in Swift 6). The package builds in Swift 5 language mode (raw pointers and a C abort callback); the public API
is `Sendable`-clean.

Rules (twins of the Kotlin engine):

* **RAM guard** before load: `need = bytes + nCtx * kvBytesPerToken + 300 MiB` (`RamRule`, same as Kotlin
  `RamRule.need`) against `os_proc_available_memory()` on iOS/watchOS (a zero reading falls back to physical memory) and
  `ProcessInfo.physicalMemory` on macOS; `need > available` throws `modelOOM(needed:available:)`. A missing file throws
  `modelAbsent`.
* **Overflow**: `contextOverflow` iff `promptTokens >= nCtx`, or `maxTokens` is given and `promptTokens + maxTokens > nCtx`.
  The check runs before decode; there is no silent truncation. `maxTokens == nil` means `nCtx - promptTokens`.
* **Chat template**: `llama_chat_apply_template` with the model's embedded template (tokenised with special tokens
  parsed, none added); if the model has none, or the template is unsupported, the fallback is every message as
  `"<role>: <content>\n"` followed by `"assistant:"`.
* **Single flight**: decode runs on one private serial queue (not on the actor), so requests run one at a time in
  submission order and `cancel()` stays responsive. `cancel()` raises a flag that is checked between tokens **and** by an
  abort callback installed with `llama_set_abort_callback`, so a running prefill is interrupted; the stream then finishes
  (within 1 s, C4a/C4b) throwing `AsomEngineError.cancelled`. A consumer that stops iterating also cancels its request.
* **GPU**: simulators and watchOS force `nGpuLayers = 0` (CPU). On an iOS device the default is Metal; the app calls
  `suspendGPU()` on `willResignActive`, which cancels running requests and releases a GPU-loaded model; the next request
  reloads it lazily with the same parameters. A CPU load is untouched.
* **nll**: mean negative log-likelihood in nats per token, scored in windows of `min(nCtx, trained context, nBatch)`
  tokens with a fresh KV cache per window.

## Conformance twin (`EngineConformance`)

Same ids and pass rules as `core/inference-api` `EngineConformance.kt`: C1 loaded, C2 16-token greedy reply, C3 two
seeded greedy runs byte-equal, C4a cancel during generation (<= 1000 ms, next request works), C4b long-prompt prefill
cancel (stories15m, `w1 .. w500` = 1894 tokens at nCtx 2048, cancelled 50 ms after submit; the detail records
`abortHitPrefill`), C5 typed overflow on a second engine at nCtx 128 (stories260k, a 400-word prompt), C6 instruct "2+3"
contains 5, C7 speed (informational: ttft, tok/s), plus `NLL`: finite and below `ln(n_vocab)` on the pinned 2 KB
public-domain sample (`Tests/AsomEngineTests/Resources/public_domain_sample.txt`, source in `SOURCE.md`). Results
print as `CONFORMANCE <label> <id> <PASS|FAIL|SKIPPED|ABSENT> <ms> <detail>`.

Test inputs: the models arrive as paths in `ASOM_MODEL_STORIES260K`, `ASOM_MODEL_STORIES15M`, `ASOM_MODEL_INSTRUCT`
(xcodebuild: prefix `TEST_RUNNER_`). `ASOM_CONFORMANCE_PROFILE` is `full` (macOS host), `mobile` (iPhone/iPad
simulators, no instruct model) or `watch` (stories260k C2/C3). A model the profile needs but the environment lacks is a
**failure** (`XCTFail`), never a skip.

## Evidence and S2-W1 result format

CI appends `asom.evidence/1` lines (`step: "S2"`, `workflow: "apple-engine"`) to `evidence.jsonl`:

| Level | Meaning here |
|---|---|
| E0 | stub build and `StubTests`/`LogicTests` (no artifacts) |
| E1 | unsigned build of a slice (xcframework slices, watch slices) |
| E3 | SIMULATOR inference (iPhone, iPad, Apple Watch simulators, CPU) |
| E4 | VIRTUALIZED hosted macOS runner inference (**not device evidence**) |
| BLOCKED | a lane that could not run; an extra `reason` key says why |

iOS device arm64, watchOS arm64 and arm64_32 are **E1 only**; every device row stays NEEDS-DEVICE-VALIDATION (OD-2: no
Apple Team ID, nothing is signed). The Intel macOS job is informational.

The spike S2-W1 is recorded either way, in `Artifacts/watch-status.json` (uploaded with the watch artifact) and as
evidence lines. Distinct outcomes, never conflated:

* `BLOCKED(S2-W1 arm64_32: <error>)`: the ILP32 slice did not compile; the build continues with the arm64 slices.
  arm64_32 runtime is device-only (NDV) in any case.
* `BLOCKED(S2-W1 <sdk>-<arch>: <error>)` / `BLOCKED(S2-W1 xcframework packaging)`: an arm64 slice or the packaging failed.
  Per OD-S2-3 the Apple Watch then has download but no local inference and the S2 gate stays BLOCKED(S2-W1).
* `BLOCKED(watchOS simulator runtime missing)`: the hosted image has no watchOS simulator runtime even after
  `xcodebuild -downloadPlatform watchOS`. **This is not an S2-W1 failure**; the slices are still built (E1).
* `BLOCKED(S2-W1 watch simulator test: <reason>)`: the slices built but the simulator test did not pass inside the test run.
  A scheme/simulator/boot setup failure is labelled `BLOCKED(watch simulator CI setup ...)` instead and is not S2-W1.
* Integrator note: `tools/evidence/matrix.py` at this base accepts platform keys `macos-arm64`/`macos-x86_64` (this package emits
  `macos-arm64`) but rejects level `BLOCKED` and platform `apple`; filter those lines or extend matrix.py before merging.

## Running locally (macOS with Xcode)

```
cd apple/AsomEngine
scripts/build_xcframework.sh                       # Artifacts/llama.xcframework (+ manifest.json)
scripts/build_watch.sh                             # Artifacts/LlamaWatch.xcframework (spike S2-W1)
export ASOM_MODEL_STORIES260K=$(scripts/fetch_ci_model.sh stories260k)
export ASOM_MODEL_STORIES15M=$(scripts/fetch_ci_model.sh stories15m)
export ASOM_MODEL_INSTRUCT=$(scripts/fetch_ci_model.sh smollm2-360m-instruct-q8)
swift test                                         # all three test targets
ASOM_ENGINE_FORCE_STUB=1 swift test --filter 'StubTests|LogicTests'   # stub lane (after swift package reset)
```

## What was checked without Apple tools (Linux, 2026-12-09)

* `bash -n` on all scripts; `evidence.py`, `pick_sim.py`, `make_manifest.py` self-tests.
* `fetch_ci_model.sh stories260k` downloaded and sha-verified the pinned file; an unknown id fails.
* A C program using the same llama.cpp calls as `NativeLlama.swift`, built against the pin with the mandatory options on
  Linux x86_64: the nll algorithm on the pinned sample gave 3.06 nats/token on stories260k (below ln 512 = 6.24); two
  greedy runs were identical; `llama_set_abort_callback` made a prefill return 2 (aborted) in 2 ms on stories15m while an
  uncancelled 1894-token prefill took 444 ms; `w1 .. w500` tokenises to 1894 tokens with the stories15m vocabulary.

None of that exercises Swift, the xcframework scripts, Metal, the simulators or watchOS.
