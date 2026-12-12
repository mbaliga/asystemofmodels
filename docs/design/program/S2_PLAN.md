# S2 build plan (revision 2): one-click catalogue + on-device llama.cpp engine on every device

Planner session 2026-12-09. This is read-only planning: nothing below has been built. **Base: repo HEAD `c5d4c36`** (revision 1 wrongly said `8dfc606`). The current isolation pins are `lab/LAB_BASE_SHA` = `desktop/DESKTOP_BASE_SHA` = `ubuntu-touch/UT_BASE_SHA` = `a079302fcde69fe1df4950d5028dc523d1dcaf64`. Every builder worktree branches from the current `main` HEAD (>= `c5d4c36`), and every re-pin starts from those pins. Evidence labels follow ARCHITECTURE.md §3.2 (E0..E5, D). Only a real-device run closes a device row (AD-10), so every device row in this plan stays **NEEDS-DEVICE-VALIDATION (NDV)**.

## 0. What this planner checked on this machine (2026-12-09)

| Fact | How | Result |
|---|---|---|
| llama.cpp pin | `git fetch --depth 1 refs/tags/<t>`, `git log -1 --format=%cI` | b13119 and b13085 are newer than 14 days. **Pin: `b12650`, commit `dd53f70d089f8b57db9d9e4f44f3201a16668637`, tree `5fedd2f857b34ae04017fca8b5b124fd10cf2b74`, 2026-11-23.** MIT. Re-fetched today; commit and tree match. |
| Fetching | GitHub codeload tarball | HTTP 403 through this proxy, so the lock pins commit + tree (deviation D-S2-2 below). |
| Real inference at the pin | cmake + gcc, `GGML_NATIVE=OFF`, static, linux x86_64 | stories15M-q4_0 produced coherent text. SmolLM2-360M-Instruct Q8_0 answered "2 + 3 is 5.". This is LAB evidence. |
| CMake facts at the pin (verified in this revision) | read `ggml/src/CMakeLists.txt`, `ggml/src/ggml-cpu/CMakeLists.txt`, `ggml/CMakeLists.txt`, `CMakeLists.txt`, `build-xcframework.sh`, `include/llama.h` | (a) The ARM branch of `GGML_CPU_ALL_VARIANTS` handles Linux, Android and APPLE only; anything else hits `FATAL_ERROR "Unsupported ARM target OS"` (line 548), so Windows arm64 cannot use DL variants. MSVC on ARM is FATAL without `GGML_NATIVE=ON`. (b) `LLAMA_CURL` is a deprecated WARNING-only option. `LLAMA_BUILD_COMMON/TESTS/TOOLS/EXAMPLES/SERVER/APP` default to `LLAMA_STANDALONE`. `LLAMA_USE_PREBUILT_UI` defaults ON. `LLAMA_OPENSSL` defaults ON. `LLAMA_CONNECT` defaults OFF. (c) `INS_ENB` is ON when `GGML_NATIVE=OFF` on a non-cross build, which turns on `GGML_SSE42/AVX/AVX2/BMI2`. It is OFF when cross-compiling or when `SOURCE_DATE_EPOCH` is set. (d) `llama_set_abort_callback` and `llama_context_params.abort_callback` exist. (e) `build-xcframework.sh` takes build names as arguments, emits `framework module llama`, and has no watchOS slice. |
| Model sha256 | full download + `sha256sum` | 8 files hashed by the planner, all equal to the ARCHITECTURE §5.4 pins: stories260K, stories15M-q4_0, SmolLM2-135M-Instruct Q4_K_M and Q8_0, SmolLM2-360M-Instruct Q8_0, qwen2.5-0.5b-instruct q4_k_m, Qwen3-0.6B Q8_0, Qwen3-Embedding-0.6B Q8_0. smollm2-1.7b-instruct-q4km (1,055,609,536 B) is **below 1 GiB** and is hashed by s2-foundation and catalogue-live. Qwen3-1.7B, 4B, 8B and 14B are > 1 GiB and HF-reported until hashed (see §7). |
| Redirects | `curl -w` | Exactly one hop, `huggingface.co` -> `us.aws.cdn.hf.co`. Allow-list: `huggingface.co`, `*.hf.co`. |
| Seams | code read at `c5d4c36` | `CatalogueParser` rejects `version != 1` and ignores unknown keys. `LocalEngine` has `hasLocalEngine` + `chatCompletion`. `Router.plan` throws `LOCAL_ENGINE_ABSENT` for local-only. `AsomServer` hard-codes `hasLocalEngine=false`. It supports an ephemeral port (`resolvedConnectors().first().port`) and rejects requests without a bearer token (`NOT_PAIRED`). `/v1/models` lists concrete models of keyed providers plus virtual models. **Android `ServiceLocator.installDownloadLedgerSink` is fail-open** (`runCatching{}.onFailure{ledgerDegraded}`). **`wear/` manifest has no INTERNET permission.** The merged app and wear manifests have `extractNativeLibs="false"`. desktop and UT settings map `:core` explicitly, then children; UT maps `../../desktop/node-core`. `lab/tools/isolation.py` PROTECTED does **not** include `engine/` or `fixtures/`. The UT checklist lives at `ubuntu-touch/docs/DEVICE_CHECKLIST_UT.md`. The existing error codes include `MODEL_UNKNOWN(404)` and `LOCAL_ENGINE_ABSENT(501)`. The roadmap v2 contract delta is `THERMAL_HOLD`, `MODEL_OOM`, `CONTEXT_OVERFLOW`. |
| Toolchain here | `ls /opt/android-sdk` | SDK present: build-tools, cmdline-tools, platform-tools, platforms. **No NDK and no cmake package**; both install via sdkmanager. No Swift/Xcode/Qt: Apple and QML items are CI-ONLY. |

## 1. Packages, waves and merge order

| Key | Scope | Depends on | Wave |
|---|---|---|---|
| `s2-foundation` | catalogue additions, starter fixture, fit, downloader, RamRule (`:core:catalogue`); LocalEngine surface + conformance (`:core:inference-api`); contract; local routing (`:core:routing`, `:server`); `engine/llama.lock` + fetch tool; catalogue-live; version-catalog entries; S2 DECISIONS rows | none | 1 |
| `s2-engine-jvm` | `engine/` separate build: C shim + JNI, `LlamaLocalEngine`, native builds (6 desktop + 3 Android ABIs), the `:engine` + `:engine:jni` mappings in desktop and UT settings, conformance + AsomServer E2E | foundation | 2 |
| `s2-apple-engine` | `apple/AsomEngine` (iOS/macOS xcframework + watchOS CMake slices, both optional at manifest time, with a stub fallback), Swift API + Swift conformance; spike S2-W1 | foundation | 2 |
| `s2-android-wear` | `:app`, `:wear`, `:storage`, `:ledger`, root settings (`:engine:android` opt-in); per-hop fail-closed ledger; extractNativeLibs; Wear INTERNET; emulator inference | foundation, engine-jvm | 3 |
| `s2-desktop` | `desktop/app-ui` + `desktop/node-core` one-click in-process on 6 runners (+ Intel informational) | foundation, engine-jvm | 3 (merges before s2-ubuntu-touch) |
| `s2-ubuntu-touch` | ut-host engine + downloader + QML pages + aarch64 libs in the click | foundation, engine-jvm, **s2-desktop merged first (node-core)** | 3 (merges last of desktop/UT; rebases on s2-desktop and re-runs utTest) |
| `s2-apple-app` | `apple/AsomModels` + `apple/App` screens | foundation, apple-engine | 3 |

Owned paths are disjoint within each wave. `gradle/libs.versions.toml` is owned by s2-foundation in wave 1 and by s2-android-wear in wave 3. s2-engine-jvm only consumes it; foundation pre-adds every entry it needs. ERRATA files `desktop/ERRATA.md` and `ubuntu-touch/ERRATA.md` are **integrator-owned**. Packages record their errata in their `docs/s2/*.md` "Errata" section, and `engine/ERRATA.md` is engine-jvm's. The UT and desktop `settings.gradle.kts` `:engine`/`:engine:jni` lines are owned by s2-engine-jvm (wave 2), so the wave-3 desktop/UT coupling is gone: node-core can depend on `:engine:jni` and the UT build already maps it. s2-desktop's other `desktop/settings.gradle.kts` edits are none.

## 2. Contract additions (additive; recorded for AD-8 / roadmap §14.10)
There are no new endpoints, no new header names and **no new error codes beyond the roadmap v2 delta**.
1. `X-Asom-Egress: local` is now emitted (the value already exists).
2. `X-Asom-Served-By: local:<modelId>` is emitted for local serves (ARCHITECTURE §6 D12).
3. `/v1/models` adds installed local models with `owned_by: "asom-local"`, **only for ids that no keyed provider lists** (one entry per id; the provider entry wins in the listing). This is tested.
4. `hasLocalEngine` in `/admin/health` and discovery `Capabilities` becomes truthful.
5. Error codes `CONTEXT_OVERFLOW` (400, invalid_request_error) and `MODEL_OOM` (503, server_error), both from roadmap v2. **`LOCAL_MODEL_ABSENT` is dropped (defect 28).** A local-only request with an engine but no installed model, or for a concrete id that is not installed, uses the existing `MODEL_UNKNOWN` (404) with the message "model not installed locally". OD-S2-2 now only asks whether the owner wants a dedicated code later.
6. Ledger: `egress: local` rows (bytesOut 0, tokens counted, costBasis none). One `egress: download` row per HTTP request or redirect hop, written durably when response headers arrive and before any body byte (status 0 on connect failure); `servedProvider` = host, `servedModel` = file name. No schema change. Every sink is fail-closed: if the sink cannot persist, the body is not read.
7. Catalogue (version stays 1; all fields optional). On `models[]`: `licence`, `publisher`, `params`, `deviceClasses`, `oneClick{starterFor, order}`, `chatTemplate`, `minRamBytes`, `ciOnly`. On `files[]`: `revision`, `format`, `kvBytesPerToken`, `hosts`, `shaSource` (`"hashed"` | `"hf-reported"`, shown on the consent sheet).
8. Routing: local-only with no engine -> 501 `LOCAL_ENGINE_ABSENT` (unchanged); engine present but the model is not installed -> 404 `MODEL_UNKNOWN`. A concrete id that is installed and listed by no keyed provider is served locally under any policy. If a provider also lists it, normal policy applies (local-only forces local). `auto` routing of virtual models is unchanged in S2.
9. `max_tokens` semantics for local serves: if absent, the default is `n_ctx - promptTokens`, and generation stops at n_ctx with `finish_reason: "length"`. `CONTEXT_OVERFLOW` iff `promptTokens >= n_ctx`, or `max_tokens` is given and `promptTokens + max_tokens > n_ctx`. The check runs before decode; there is no silent truncation.

## 3. Pins handed to builders
- `engine/llama.lock`: `{"schema":"asom.llama-lock/1","repo":"https://github.com/ggml-org/llama.cpp","tag":"b12650","commit":"dd53f70d089f8b57db9d9e4f44f3201a16668637","tree":"5fedd2f857b34ae04017fca8b5b124fd10cf2b74","committedAt":"2026-11-23T09:54:42+02:00","licence":"MIT"}`. Fetched in CI and never committed.
- **Mandatory llama.cpp CMake options in every build (invariant 1, defect 14):** `LLAMA_BUILD_COMMON=OFF LLAMA_BUILD_TESTS=OFF LLAMA_BUILD_TOOLS=OFF LLAMA_BUILD_EXAMPLES=OFF LLAMA_BUILD_SERVER=OFF LLAMA_BUILD_APP=OFF LLAMA_BUILD_UI=OFF LLAMA_USE_PREBUILT_UI=OFF LLAMA_CONNECT=OFF LLAMA_OPENSSL=OFF LLAMA_TOOLS_INSTALL=OFF`. `LLAMA_CURL` is deprecated and is not relied on. Each build also checks its produced binaries for network symbols (`nm`/`dumpbin` grep for `curl_`, `SSL_`, `connect`, `getaddrinfo`, `WSAStartup`): there must be none.
- Starter fixture: the 13 rows of ARCHITECTURE §5.4 at `/resolve/<40-hex>/` URLs. 9 rows are hashed by us (`shaSource: hashed`), 4 are HF-reported (`hf-reported`).
- CI models: stories260K (determinism, cancel, overflow), stories15M (one-click E2E and prefill-cancel), SmolLM2-360M-Instruct (instruct check C6). The stories models are `ciOnly` and never one-click (OD-15).
- RAM rule (one function, `RamRule.need(bytes, kvBytesPerToken, nCtx) = bytes + nCtx*kvBytesPerToken + 300 MiB`, in `:core:catalogue`, mirrored in Swift). Fit and the engine guard use the **same nCtx per class**: watch 1024, every other class 2048, which is also the engine `EngineConfig.nCtx` default. The catalogue `minRamBytes` is the need at nCtx 2048. This is a recorded deviation from the 4096-token rule in benchmark.md 4.4.

## 4. Intel macOS
The Mac app is the Compose desktop app (OD-1). darwin-x86_64 is built CPU-only with Metal OFF and **explicit** `GGML_SSE42=ON GGML_AVX=ON GGML_AVX2=ON GGML_BMI2=ON GGML_FMA=ON GGML_F16C=ON`, recorded in native-manifest.json. The job asserts at runtime (`asom_backend_info`) that the CPU backend reports AVX2 before claiming it. Defect 13 is partly rejected: at this pin, a non-cross host build with `GGML_NATIVE=OFF` already enables SSE4.2/AVX/AVX2/BMI2 through `INS_ENB`, so the build would not have been SSE-only. FMA/F16C do default with it, but making the flags explicit removes the dependency on cross-compile/`SOURCE_DATE_EPOCH` detection, so they are now set. s2-engine-jvm and s2-desktop run on `macos-15-intel` (E4); `macos-26-intel` is informational. s2-apple-engine has an informational Intel `swift test`. The Intel starter is `qwen3-1.7b` (`laptop:macos-x86_64`). Every job asserts `uname -m`. Rosetta is never Intel evidence. The hosted Intel lane is expected to end around 2027. The Intel Mac device row is NDV (OD-3).

## 5. Integrator steps (no package does these)
- **Re-pin R1 after s2-foundation** (core/, server/, gradle/ changed). Starting from `a079302…`, update `lab/LAB_BASE_SHA`, `desktop/DESKTOP_BASE_SHA` and `ubuntu-touch/UT_BASE_SHA`, add one ERRATA row each (lab/desktop/ubuntu-touch ERRATA are integrator-owned) and bump each `ROOT_TEST_BASELINE`. **In the same change add `engine` and `fixtures` to `lab/tools/isolation.py` PROTECTED** and to any copy the desktop/UT isolation checks use (defect 25: after S2 both feed the root build through `:engine:*` and the processResources copy). Paste the `isolation.sh` outputs into PROGRESS.md.
- **Re-pin R2 after s2-engine-jvm** (`engine/` is now protected).
- **Re-pin R3 after s2-android-wear** (app/, storage/, ledger/, settings.gradle.kts, gradle/).
- Add the 7 new workflows (`s2-foundation`, `catalogue-live`, `engine-native`, `apple-engine`, `android-engine`, `desktop-engine`, `ubuntu-touch-engine`, `apple-models`; 8 files in total including catalogue-live) to `desktop/tools/check_workflows.py` DEFAULT and to `cleanup-artifacts.yml`.
- Merge evidence into `docs/VERIFICATION_MATRIX.md` with `tools/evidence/matrix.py`, and write the PROGRESS.md S2 gate entries with run URLs.
- Enforce wave-3 merge order: s2-desktop before s2-ubuntu-touch. Merge s2-ubuntu-touch only after its rebased utTest is green.
- Run S1 workflows (`ci.yml`, `android-app.yml`, `apple-app.yml`, `desktop-app.yml`, `ubuntu-touch.yml`, `ubuntu-touch-app.yml`) on each merge. They must stay green **unedited**. That is possible because native engine builds are opt-in (Android `-Pasom.engine.native=true`; Apple artifacts optional with a stub; desktop/UT a missing native dir means NoopEngine).
- Cross-check that `apple/App/Resources/catalogue.starter.v1.json` is byte-equal to `fixtures/catalogue.starter.v1.json` after any later fixture edit.

## 6. Owner decisions and recorded deviations
s2-foundation writes all of these into `docs/design/program/DECISIONS.md` (an "S2 decisions and deviations" section) in wave 1.
- **OD-S2-1** (acting). Desktop, UT, Wear and Apple run the engine in-process with no 127.0.0.1:11435 listener (D23/D25 open). Android phone/tablet serves HTTP. engine-jvm proves the HTTP path on every desktop OS with AsomServer + LlamaLocalEngine in CI.
- **OD-S2-2** (non-blocking now). `LOCAL_MODEL_ABSENT` is dropped and `MODEL_UNKNOWN` is reused; the owner may ask for a dedicated code later (contract change, sign-off).
- **OD-S2-3** (acting). If S2-W1 fails, the Apple Watch has download but no local inference, and the **S2 gate stays open: BLOCKED(S2-W1)**. The WatchConnectivity relay fallback (ARCHITECTURE §5.1) is deferred to S3; this is a deviation, recorded.
- **OD-S2-4** (assumption). RAM permille: watch 600, phone/tablet 700, others 750. When the platform reports a per-app limit (watchOS `os_proc_available_memory`, Android `ActivityManager.MemoryInfo.availMem`), fit also requires `need <= availableAppBytes`. Watch fit is **unvalidated against jetsam/LMK limits** until a device run.
- **OD-S2-5** (acting). Wear OS gains the INTERNET permission, used only after the owner taps Download. The S1 Wear DV posture "airplane mode shows no network attempt" becomes "no network attempt unless the owner taps Download". Recorded.
- **Deviations from ARCHITECTURE:**
  - D-S2-1: Android `:engine-llama` becomes `:engine:jni` (pure JVM, shared with desktop/UT) + `:engine:android` (NDK build, opt-in).
  - D-S2-2: the lock is commit + tree, not tarball URL + sha256 (codeload 403 in the sandbox; git tree hashes are content-addressed).
  - D-S2-3: the pin is b12650, not b13085 (b13085 is under the 14-day rule).
  - D-S2-4: `apple/AsomEngineWatch` is merged into `apple/AsomEngine` (SwiftPM forbids target paths outside the package root, and the Swift sources are shared). Each binary target is optional at manifest time with a stub fallback, so a failed S2-W1 does not break iOS/macOS resolution.
  - D-S2-5: WatchConnectivity fallback deferred to S3.
  - D-S2-6: iOS one-click uses a **foreground default-session data task**, not a background URLSession (background sessions do not call `willPerformHTTPRedirection` and cannot do per-hop rows, the allow-list, streaming sha or Range resume).
  - D-S2-7: the fit uses the engine nCtx (2048 / watch 1024), not 4096.
  - D-S2-8: the catalogue-live hash threshold is 1 GiB (1,073,741,824 B), not "1 GB"; this hashes 9 files.
  - D-S2-9: Android packages native libs with `useLegacyPackaging=true` (extractNativeLibs) so the ggml DL CPU variants can be found on disk.
  - Steam Deck correction: x86_64, handheld class via DMI.

## 7. S2 gate (from ARCHITECTURE §8), stated per lane
- **CI, inference executed (E3/E4).** Linux x86_64 and aarch64, Windows x64 and arm64, macOS arm64 and x86_64: engine conformance + AsomServer E2E + desktop one-click (E4 VIRTUALIZED). Android phone and tablet emulator x86_64 (E3 EMULATOR, x86 DL variants only). Wear emulator x86_64 (E3). iPhone and iPad simulator (E3 SIMULATOR, CPU). Apple Watch simulator arm64 (E3, if S2-W1 passes). Ubuntu 24.04 aarch64 hosted VM running the node jar (E4 VIRTUALIZED; **not Lomiri, not click confinement**).
- **CI, built but never executed (E1 only, device = NDV):** Android arm64-v8a (the ARM DL variants never load in CI), Android armeabi-v7a, Wear arm64-v8a/armeabi-v7a, iOS device arm64 and Metal path, watchOS arm64 and arm64_32, the UT click under Lomiri.
- **Gate is NOT met (stays BLOCKED) if any of:** S2-W1 BLOCKED (watchOS has no inference); the Wear emulator lane falls back to Robolectric (E2 proves no inference); any desktop runner is BLOCKED; the iOS/iPad simulator lane has no real inference. Those lanes are recorded BLOCKED(<reason>) and are not counted as passed.
- Also required: catalogue parser, fit and downloader tests green; spike S2-W1 recorded either way.
- **Device (DV-S2, owner, NDV until run):**
  - one-click of the class starter
  - a ledger row before the transfer
  - a tampered file is refused
  - airplane mode still answers, with tok/s shown
  - the governor is visible
  - **the owner (or the `catalogue-live` hash-large dispatch run) hashes the 4 > 1 GiB starters (qwen3-1.7b, qwen3-4b, qwen3-8b, qwen3-14b) and the result matches the pin.** The phone, tablet, Intel-Mac, handheld/laptop and desktop/Apple-silicon starter rows cannot close until then; until then the consent sheet shows "checksum: HF-reported".

## 8. Risks
- Android DL CPU ARM variants are unexecuted in CI. The fallback is static baseline builds plus an ERRATA row.
- Extracted native libs grow the install size (D-S2-9).
- 16 KB page alignment (Android 15+).
- Windows arm64 runs a single clang-cl baseline (no DL variants at this pin).
- Hosted macOS Metal is unreliable (informational).
- watchOS arm64_32 can be proven only on a device.
- Hosted watchOS simulator runtimes may be absent: download, or BLOCKED(runtime missing), which is distinct from S2-W1.
- HF CDN host drift (`*.hf.co`).
- CI egress and cache cost (the hash-large run is manual).
- Every protected-path change requires a re-pin (R1–R3).
- The iOS foreground download pauses when the app is suspended and resumes by Range on return.

## 9. Reviewer defect disposition (revision 2)
| # | Verdict | Fix location |
|---|---|---|
| 1 | Accepted (verified line 548 + ggml-cpu:118) | engine-jvm: Windows arm64 = clang-cl, `GGML_BACKEND_DL=OFF`, `GGML_CPU_ARM_ARCH=armv8.2-a+dotprod`, shared single lib, ERRATA row |
| 2 | Accepted (merged manifests show extractNativeLibs=false) | android-wear: `useLegacyPackaging=true` in app and wear + `NativeLoader.backendDir = applicationInfo.nativeLibraryDir`; build check + instrumented CPU-backend assertion |
| 3 | Accepted | engine-jvm: RPATH `$ORIGIN` / `@loader_path` + `@rpath` install names; Windows explicit load order from native-manifest `loadOrder`; CI checks readelf/otool/dumpbin |
| 4 | Accepted (abort_callback present) | engine-jvm + apple-engine: abort callback; C4 includes a long-prefill cancel with stories15m |
| 5, 24 | Accepted | apple-app: foreground default-session data task (D-S2-6) |
| 6, 20 | Accepted | apple-engine: binary targets optional at manifest time + stub implementation; distinct modules `llama` / `LlamaWatch`; apple-models has an S1-compat job |
| 7, 34 | Accepted | `public nonisolated let info: EngineInfo` |
| 8, 21 | Accepted | the UT `:engine:jni` mapping moves to engine-jvm (wave 2); desktop merges before UT |
| 9 | Accepted | `:engine` -> `engine/` mapped explicitly; `engine/build.gradle.kts` inert (comment-only, guarded by a test) |
| 10, 26 | Accepted | 1 GiB threshold (D-S2-8); 9 hashed, 4 NOV |
| 11 | Accepted | gguf_meta fallbacks specified; unknown arch = fail closed |
| 12 | Accepted | RamRule with class nCtx; availableAppBytes; watch fit labelled unvalidated |
| 13 | Partly rejected (INS_ENB already enables AVX2 on non-cross builds at the pin) | flags made explicit anyway + runtime AVX2 assertion |
| 14 | Accepted (option defaults verified) | §3 mandatory options + binary symbol check |
| 15 | Accepted | contract item 9; C5 pinned to stories260k with nCtx 128 |
| 16 | Accepted | apple-engine / apple-app: runtime check + `xcodebuild -downloadPlatform watchOS`, else BLOCKED(runtime missing) |
| 17 | Accepted | the example is not a pin; record the installed NDK |
| 18 | Accepted | base `c5d4c36`, pins `a079302…` |
| 19 | Accepted | `:engine:android` included only with `-Pasom.engine.native=true`; without it the app builds as NoopEngine; S1 workflows unedited |
| 22 | Accepted (verified) | android-wear: sink rethrows; tests |
| 23 | Accepted (verified) | OD-S2-5 |
| 25 | Accepted | integrator R1 adds engine/ and fixtures/ to PROTECTED |
| 27 | Accepted | §7 device-gate item + catalogue-live hash-large dispatch + `shaSource` on the consent sheet |
| 28 | Accepted | MODEL_UNKNOWN reused; no new code |
| 29 | Accepted | §6 D-S2-1..9 written into DECISIONS.md by foundation |
| 30 | Accepted | §7 gate not met cases |
| 31 | Accepted | §7 per-ABI E1/NDV list |
| 32 | Accepted | (a) foundation pre-adds catalog entries; (b) ERRATA files integrator-owned; (c) exact path `ubuntu-touch/docs/DEVICE_CHECKLIST_UT.md` |
| 33 | Accepted | port 0 + a TokenValidator/bearer in tests; 11435 only in an explicit opt-in E2E |
| 35 | Accepted | `allowsCellularAccess=false` (+ `allowsExpensiveNetworkAccess=false`) |
| 36 | Accepted (handler verified) | contract item 3 dedup + test |