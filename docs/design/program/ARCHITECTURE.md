# asom program architecture, owner directive 2026-12-08 (S1 to S4)

Status: ADOPTED DESIGN (PLAN). Nothing in this file has been built. Judge session, 2026-12-08, repo at `7ac8d44`, Hyle clone at `f2d9d474823500ae77378858d1786e1fa13b3df7`.
Evidence labels are the repo's own: LAB, CI (hosted VM), EMULATOR EVIDENCE, SIMULATOR, VIRTUALIZED - NOT DEVICE EVIDENCE, NEEDS-DEVICE-VALIDATION (NDV), NEEDS-OWNER-VALIDATION (NOV). Only a run on a real device closes a device item (AD-10).

## 0. What the judge checked in this session

| Fact | How it was checked | Result |
|---|---|---|
| Hosted runner labels | `actions/runner-images` README fetched today | `ubuntu-latest` = **Ubuntu 26.04**; `ubuntu-24.04`, `ubuntu-24.04-arm`, `windows-2025`, `windows-11-arm` exist; `macos-latest` = `macos-26` (arm64); x64 macOS labels are `macos-15-intel` (also `macos-15-large`) and `macos-26-intel` (also `macos-26-large`, `macos-latest-large`). |
| Intel macOS lane | same README | **`macos-15-intel` is the primary Intel label (high confidence it exists and is a standard, non-`-large` runner)**. `macos-26-intel` also exists (high confidence it exists; medium-high that it bills as standard, because it is not a `-large` suffix). GitHub has said x64 macOS images end; plan for the Intel lane to disappear around 2027 (medium confidence on the date). Every Intel job asserts `uname -m` = `x86_64` first. |
| Model URLs | `curl -I` on every starter URL in section 5.4 | every one answered 302 with `x-linked-size` and `x-linked-etag` equal to the values listed. `HuggingFaceTB/SmolLM2-135M-Instruct-GGUF` answers 401 (no first-party 135M-Instruct GGUF). Files were not downloaded and hashed here. |
| Catalogue parser | `core/catalogue/.../CatalogueParser.kt` | `ignoreUnknownKeys = true` **and** `version != 1` is rejected. So additions must keep `version: 1` (Design 2's `version: 2` would break every v1 parser). |
| Compose for Desktop artifacts | Maven Central metadata | `org.jetbrains.compose.desktop:desktop-jvm-windows-arm64` first exists at **1.8.0** (not in 1.7.x, so Design 2's CMP 1.7.3 pin has no Windows arm64 build); latest 1.13.0. `material3-desktop` 1.8.2 exists. CMP depends on `androidx.collection:collection-jvm` / `androidx.annotation:annotation-jvm`, which are **404 on Maven Central and 200 on Google Maven** (so `desktop/settings.gradle.kts` needs a `google()` repository filtered to `androidx.*`). |
| Hyle fonts | `fc-scan`, `sha256sum` | Hyle Grotesk Classic (family "Hyle Grotesk Classic", 4 weights) and Hyle Grotesk Plus are both OFL-only per their `LICENSE-NOTE.txt`. **The only `OFL.txt` in Hyle (`fonts/HyleDeco/OFL.txt`) is a placeholder** ("[Full OFL 1.1 legal text to be appended before submission]", copyright URL `github.com/CONFIRM/...`). No design noticed this. |
| Hyle token files | `sha256sum` | `HyleTokens.kt` `15c5b6d9...` (= asom `app/` copy), `HyleTokens.swift` `27215862...726d`, QML `e33682b0...` (= `ubuntu-touch/qml/tokens/`). The Swift file uses only `SwiftUI.Color`, `UIColor`/`NSColor` behind `canImport`, so it should compile on watchOS (UNVERIFIED until CI). Hyle's `apple/HyleTokens/Package.swift` declares iOS 15 and macOS 12 only. |
| Isolation | `lab/tools/isolation.py` PROTECTED list | `core server app vault pairing storage ledger client client-cloud sample-client gradle settings.gradle.kts build.gradle.kts gradle.properties .github/workflows/ci.yml`. Any edit there needs the later re-pin commit (pattern `bc574a7`: the three `*_BASE_SHA` files plus one ERRATA row each in `lab/`, `desktop/`, `ubuntu-touch/`). |
| Desktop node | `desktop/README.md` | `asom-node` binds no socket until D23/D25. A thin-client desktop UI (Design 1) therefore cannot work in S1 without an owner ruling. |

## 1. Judgement

| Criterion | Design 1 native-first | Design 2 maximal sharing | Design 3 verification-first |
|---|---|---|---|
| Correctness | 4: facts good; Grotesk Classic choice sound; compiled-in pin sound | 2: catalogue `version: 2` breaks the v1 parser; CMP 1.7.3 has no windows-arm64 artifact; srcDir sharing of `app/` sources into the separate `desktop/` build breaks the P3 isolation law | 4: keeps `version: 1`; runner facts right; minor: llama.cpp as a git submodule contradicts roadmap v2 P1 (fetch by lock, never committed); renaming fonts into `res/font`; B6 "accuracy" conflicts with benchmark.md section 3.4 |
| Verification honesty | 4 | 4 | 5: evidence ladder, generated matrix that cannot print "verified" below D, negative controls, DV checklists |
| Hosted-CI feasibility | 3: WinUI 3 + FlaUI, GTK + AT-SPI under xvfb, two extra toolchains | 4 | 4 |
| Repo fit | 3: honours PLATFORM_PLAN P8 but its desktop S1 is blocked on D23/D25 | 2 | 4 |
| Maintainability | 2: Kotlin, Swift, C#, Rust, QML | 4 | 4 |

**Adopted: Design 3 as the backbone**, with these grafts:
- From Design 1: Hyle Grotesk Classic (the face nearest to the Archivo that `typography.json` names); the compiled-in starter pin; fonts kept under their original file names in Android `assets/`; per-lane Hyle provenance with a cross-check; llama.cpp fetched by a lock file, never committed; watchOS networking analysis (TN3135) and the WatchConnectivity relay; Wear 32-bit ABI note.
- From Design 2: the explicit "Compose for Desktop on `kotlin("jvm")` without the `org.jetbrains.compose` Gradle plugin" build shape and its `no_kmp` guard; the `MeshScheduler` chunk list-scheduling for divisible work; the T-chat-through-the-real-server and T-cloud (explicit, cost shown) bench tasks; consent sheet listing every redirect host.
- Rejected from Design 2: compiling one Compose source tree into both `:app` and `desktop/` (crosses the separate-build law, reads as KMP in spirit). Android and desktop keep separate screen code in S1; a pure-JVM presenter module may be shared later only through the normal promotion path.

## 2. Decisions in one table

| Concern | Choice |
|---|---|
| Android phone/tablet UI | Jetpack Compose + Material3 in existing `app/` over the existing `HyleSeam` |
| Wear OS UI | Compose for Wear OS in a new root Android module `wear/` (standalone, no Data Layer) |
| iOS, iPadOS, watchOS UI | SwiftUI, one XcodeGen project `apple/App/project.yml`: universal iPhone/iPad target `AsomMobile`, independent watch app `AsomWatch` |
| macOS (arm64 and x86_64), Windows (x64 and arm64), Linux (x86_64 and aarch64, Steam Deck) UI | Compose for Desktop (CMP 1.8.2) on `kotlin("jvm")` in `desktop/app-ui`, **in-process** with `desktop/node-core`; no `org.jetbrains.compose` plugin; owner decision OD-1 |
| Ubuntu Touch UI | existing QML/Lomiri (Qt 5.15) in `ubuntu-touch/qml` |
| Engine (S2) | llama.cpp (MIT) at one pinned commit, GGUF only, sha256-pinned; JNI for every JVM host, XCFramework for iOS/iPadOS, a CPU-only CMake static library for watchOS |
| Catalogue (S2) | additive optional fields on existing `models[]`/`files[]`, `version` stays 1; compiled-in starter fixture while `CATALOGUE_URL` is OWNER-FILL |
| Transport (S3) | `lab/mesh-proto` `asom-mesh/1` promoted unchanged (TLS 1.3, mutual auth, pinned P-256, ALPN, QR + SAS); Swift requester lane on Network.framework + swift-certificates |
| Load balancing (S3) | router.md `plan()` with own-reservation queue terms (earliest estimated finish), cloud members merged per policy, chunked list scheduling for divisible work |
| Benchmark (S4) | bench-core (JVM) / AsomBenchCore (Swift) bound to the real engine; a screen in every app plus an Android launcher alias; signed manifests to paired peers; router priors |

## 3. Cross-cutting foundations (S1)

### 3.1 Hyle tokens and fonts: verbatim, locked, guarded
- Source: Hyle `f2d9d474823500ae77378858d1786e1fa13b3df7`. Copies are made with `cp` and checked with `sha256sum`; never edited.
- UI face: **Hyle Grotesk Classic**, 4 TTFs (`fonts/HyleGroteskClassic/fonts/ttf/HyleGroteskClassic-{Regular,Medium,Bold,Light}.ttf`, sha256 `c66d10a7...9b3`, `9e63eb14...5416`, `04bbf3c8...6957`, `371c55a1...0c3c`) plus `fonts/HyleGroteskClassic/LICENSE-NOTE.txt` (`f95a480c...9020`) next to every copy. Monospace: the platform monospace. Hyle Classic and Deco Pro are not vendored (Bitstream Vera chassis licence).
- OFL text: Hyle ships no complete OFL text. Lanes ship `LICENSE-NOTE.txt` verbatim and the About screen names "SIL Open Font License 1.1". The full text must be added upstream in Hyle and re-vendored before any distributed (non-CI) artifact (OD-6). asom does not author its own copy of Hyle's licence file.
- Per-lane lock fragments, schema `asom.hyle-vendor/1`, one file per lane, so lanes can be built in parallel:
  `{"schema":"asom.hyle-vendor/1","hyleCommit":"f2d9d474823500ae77378858d1786e1fa13b3df7","files":[{"dest":"<repo-relative>","source":"<hyle-relative>","sha256":"<64 hex>","mode":"verbatim|extracted"}]}`.
  `mode: extracted` is allowed only for the existing `Argb.kt` precedent (the `typealias Argb = Long` extracted from Hyle's `Hyle.kt`, documented in `app/src/main/kotlin/com/asystemofcells/hyle/README.md`); its sha256 is the asom file's own.
  Fragments: `vendor/hyle/HYLE_VENDOR.json` (canonical set: `tokens/*.json`, `tokens/MEANING.md`, the four TTFs, `LICENSE-NOTE.txt`), `app/HYLE_VENDOR.json`, `wear/HYLE_VENDOR.json`, `apple/App/HYLE_VENDOR.json`, `desktop/app-ui/HYLE_VENDOR.json`, `ubuntu-touch/HYLE_VENDOR.json`.
- Where each lane takes them:
  - Android and Wear: Kotlin `HyleTokens.kt` (existing copy in `app/`; a second verbatim copy plus `Argb.kt` in `wear/`), fonts in `src/main/assets/fonts/hyle/` under their original names, loaded with Compose `Font(path, assetManager, weight)`.
  - Apple: `HyleTokens.swift` source file only, compiled into each target (Hyle's Package.swift has no watchOS platform); fonts as bundle resources listed in `UIAppFonts` (iOS and watchOS Info.plist), checked at runtime with `UIFont(name:size:)`.
  - Desktop: verbatim `HyleTokens.kt` + `Argb.kt` in `desktop/app-ui/src/main/kotlin/com/asystemofcells/hyle/`, fonts as classpath resources, loaded with Compose desktop `Font(resource = ...)`.
  - Ubuntu Touch: existing `HyleTokens.qml`; fonts in `ubuntu-touch/assets/fonts/hyle/`, installed into the click and loaded with QML `FontLoader`. This reverses the "No font was vendored" line of `HYLE_PROVENANCE.md` (ERRATA row).
- Guards:
  - `tools/hyle/check_hyle.py`: every fragment's `dest` hash matches; every fragment names the same `hyleCommit`; no file named `HyleTokens.*`, `HyleGrotesk*.ttf` or other Hyle font file exists outside a fragment; every TTF copy has `LICENSE-NOTE.txt` beside it; `--against <hyle checkout>` compares each `source` hash with the upstream bytes; `--require <list>` makes named fragments mandatory (the integrator sets the full list after all S1 lanes merge); `--selftest` with negative controls (one-byte font mutation, token mutation, unlisted copy, commit mismatch).
  - `tools/hyle/cvd_check.py`: Machado 2009 protan/deutan/tritan simulation (severity 1.0) of violet `#8E7BFF` and cyan `#35E0FF` over `field.void`/`field.near`; asserts a minimum CIEDE2000 between the pair and WCAG contrast against the field. Thresholds are set from the measured values and written down; this is an E0 check, not a usability study.
  - Per-lane meaning guards: no colour literal outside vendored files and the seam; the seam never binds `signalDanger`, `signalSuccess`, `provenanceNative` (#C7EF9E), `smog` or any other red/green token; violet and cyan are reachable only through a `ProvenanceBadge(kind)` that always draws a glyph and a text label (LOCAL and PEER violet with distinct glyphs, CLOUD cyan square). UI tests find badges by their label text.

### 3.2 Evidence ladder
| Level | Meaning |
|---|---|
| E0 | unit or LAB test (JVM, Swift on Linux, Python) |
| E1 | platform build from a pinned toolchain, unsigned artifact |
| E2 | headless UI test on the real OS with a screenshot artifact |
| E3 | emulator or simulator run |
| E4 | real model inference on the runner CPU, labelled VIRTUALIZED - NOT DEVICE EVIDENCE |
| E5 | multi-node mesh run on one runner |
| D | owner real-device run of the checklist; the only level that closes an item |

Each CI job appends one JSON line per claim to `evidence.jsonl`, schema `asom.evidence/1`: `{"schema","platform","step","level","sha","workflow","job","runner","arch","artifact"}`, uploaded as artifact `evidence-<platform>-<job>`. `tools/evidence/matrix.py` merges downloaded files into `docs/VERIFICATION_MATRIX.md` (committed by a human after review) and refuses to print "verified" for any cell below D or a D line without a filled checklist entry (negative control included). PROGRESS.md gates paste the run URL and real output (brief section 12); builders never write PROGRESS.md, the integrator does.

### 3.3 CI conventions for every new workflow
- One new workflow file per lane; existing workflows are not edited by lane packages.
- Third-party actions pinned by full commit SHA resolved with `git ls-remote`, the tag in a comment; `permissions: contents: read`; `actions/checkout` with `persist-credentials: false`; a `concurrency` group; runners pinned to explicit labels (`ubuntu-24.04`, never `ubuntu-latest`, which is now 26.04; `macos-26` rather than `macos-latest`).
- Artifacts named `...-UNSIGNED-not-for-release`, short retention.
- Each job asserts its architecture (`uname -m` or `PROCESSOR_ARCHITECTURE`) before claiming it.

### 3.4 S1 screen set
| Screen | S1 content (no fake data; placeholders say "Arrives in step N") | Grows in |
|---|---|---|
| Status | node/app state, "No local engine yet" (NoopEngine), egress state, build sha, Hyle commit | S2 engine and model loaded; S3 mesh role |
| Models | Android: existing ModelsScreen; elsewhere "One-click models arrive in step 2" | S2 one-click download, verify, run |
| Devices | "Pairing arrives in step 3" (Android keeps its existing Hotspot screen for AIDL app pairing, which is a different thing) | S3 QR/SAS pairing, peers, cloud members |
| Bench | "Arrives in step 4" | S4 plans, consent, runs, report, publish |
| Ledger | Android: existing; desktop: read-only node ledger if node-core exposes one, else placeholder; Apple: "This app makes no network connections in step 1" (true by guard: no networking API in S1 sources) | S2 download rows, S3 peer rows |
| Keys | Android only (existing Keystore vault) | iOS and desktop after OD-7 |
| About | Hyle provenance (commit, font name, a specimen line in each weight), font licence note, build sha, licences | engine and model licences |
Watches: Status, Models, Devices, About. Tablet/iPad/desktop: list-detail navigation; phone: bottom bar/tabs.

## 4. Platform by platform

| Platform | Toolchain | Location | Hyle intake | CI (workflow, runners) | S1 evidence ceiling |
|---|---|---|---|---|---|
| Android phone and tablet | Kotlin 2.1.21, AGP 8.7.3, Compose BOM 2025.01.00, minSdk 29, targetSdk 35 | `app/` | existing `HyleTokens.kt`, assets fonts | `android-app.yml`: `ubuntu-24.04`, unit + Robolectric, lint, APK no-GMS policy, emulator API 34 `default` x86_64 phone (`pixel_7`) and tablet (`pixel_tablet`) | E3 |
| Wear OS | Compose for Wear OS (M3 if it fits compileSdk 35/AGP 8.7.3, else `androidx.wear.compose:compose-material` 1.4.x), minSdk 30, namespace `xyz.mdhv.asom.wear`, applicationId `xyz.mdhv.asom` (Wear convention; not a rename), standalone | `wear/` (root, inside the `hasAndroidSdk` block) | verbatim copy + assets fonts | same workflow; emulator `system-images;android-34;android-wear;x86_64` (package id about 75% sure; a probe step lists images first) | E3, or E2 (Robolectric) if the image does not boot |
| iOS and iPadOS | Swift 6 toolchain (Swift 5 language mode allowed if Hyle's file needs it), SwiftUI, XcodeGen, iOS 17 | `apple/App/` | `HyleTokens.swift` source, `UIAppFonts` | `apple-app.yml`: `macos-26`, `xcodebuild test` on newest iPhone and iPad simulators chosen with `simctl list -j`, XCUITest screenshots | E3 SIMULATOR |
| watchOS | SwiftUI, watchOS 10, independent app | `apple/App/` target `AsomWatch` | same | same workflow, newest Apple Watch simulator: unit tests + `simctl launch` + `simctl io screenshot` | E3 SIMULATOR |
| macOS arm64 / x86_64 | CMP 1.8.2 on `kotlin("jvm")`, JDK 21 runtime, bytecode 17 | `desktop/app-ui` (desktop build) | verbatim `HyleTokens.kt` + `Argb.kt`, resource fonts | `desktop-app.yml`: `macos-26`, `macos-15-intel` (+ informational `macos-26-intel`) | E2 |
| Windows x64 / arm64 | same | same | same | `windows-2025`, `windows-11-arm` | E2 |
| Linux x86_64 / aarch64 (Steam Deck) | same | same | same | `ubuntu-24.04`, `ubuntu-24.04-arm` under `xvfb-run` | E2 |
| Ubuntu Touch | QML/Lomiri, Qt 5.15, existing JVM node in the click | `ubuntu-touch/` | existing QML tokens, `FontLoader` | new `ubuntu-touch-app.yml` (`ubuntu-24.04`) + existing `ubuntu-touch.yml` jobs that already trigger on `ubuntu-touch/**` | E2; device NDV (OnePlus 6 is 20.04, click targets 24.04) |

Plug points for S2 to S4 (same in every lane): Models gains one-click; Status gains engine state; a Chat/Try screen appears in S2; Devices gains pairing in S3; Bench becomes live in S4. Android adds `:engine-llama` (S2), `:mesh-android` (S3, Conscrypt, CameraX + zxing-core, no ML Kit). Desktop links the JNI engine in-process (S2) and the promoted mesh (S3). Apple adds `apple/AsomEngine` (S2), `apple/AsomMesh` requester lane (S3). Ubuntu Touch loads the aarch64 JNI `.so` in its JVM node (S2), foreground only.

## 5. S2: engine and one-click catalogue

### 5.1 Engine per platform
| Host | Binding | Backend | Notes |
|---|---|---|---|
| Android arm64 (+x86_64 for the emulator, CI only) | `:engine-llama` NDK r27+ CMake JNI, implements `:core:inference-api` `LocalEngine` | CPU (NEON, dotprod/i8mm variants via `GGML_BACKEND_DL`); OpenCL/Vulkan later bake-off | in-process, D21(a) crash contract |
| Wear OS | same AAR, ABIs `arm64-v8a` **and** `armeabi-v7a` (many Wear devices run a 32-bit userspace; per-device unverified) | CPU, 2 threads, ctx 1024-2048 | requester only, never lends |
| Linux, Windows, macOS, Ubuntu Touch | `engine/jni` (pure-JVM loader, outside `:core`) + `engine/native` (C shim `asom_engine.h`: load, tokenize, prefill, generate_stream, embed, cancel, unload, stats), built per OS/arch on its own runner | linux x86_64/aarch64 CPU; windows x64 (MSVC) / arm64 (clang-cl) CPU; macOS arm64 Metal (`GGML_METAL_EMBED_LIBRARY=ON`); macOS x86_64 CPU AVX2; UT aarch64 CPU (built on `ubuntu-24.04-arm`, glibc matches UT 24.04) | native tests in a separate `engineTest` task so `jvmTest` on a bare JDK never needs the library |
| iOS, iPadOS | `apple/AsomEngine` binaryTarget from `llama.xcframework` built in CI by llama.cpp `build-xcframework.sh` at the pinned commit (ios-device, ios-sim, macos slices), cached by hash, never committed | Metal on device; CPU (`n_gpu_layers=0`) in the simulator | GPU work stops on resign-active |
| watchOS | `apple/AsomEngineWatch`: ggml + llama compiled CPU-only by a CMake toolchain for `watchos` (`arm64`, `arm64_32`) and `watchsimulator` (`arm64`) | CPU only (no Metal) | spike S2-W1 gates it; arm64_32 runtime is device-only evidence. Fallback: watch borrows from its iPhone over WatchConnectivity |

Engine pin: `engine/llama.lock` (tag, commit, tarball URL, sha256; newest tag at least 14 days old at implementation; llama.cpp `b13085` was the newest tag on 2026-12-08 per Design 3, not re-checked here), fetched in CI, never committed. Rejected for v2 (kept for the v2 P6 bake-off behind the seam): MLX Swift (MIT, Apple silicon only, second format), ONNX Runtime GenAI (MIT, second format), MLC LLM (Apache-2.0, per-model compile), MediaPipe LLM / LiteRT-LM (Apache-2.0, `.task`/`.litertlm` formats), ExecuTorch (BSD, per-SoC work), DirectML/Windows ML (OS-mediated downloads cannot be ledgered).

Engine conformance suite (written once against `:core:inference-api`, Swift twin): load/unload; greedy determinism on the same lane (stories260K, temp 0, 32 tokens; no cross-ISA byte equality); NLL on a pinned 2 KB public-domain text within a self-oracled lane band (labelled self-oracled); instruct check with SmolLM2-360M-Instruct ("What is 2+3? Reply with only the number." contains `5`); cancel within 1 s; typed `CONTEXT_OVERFLOW`; typed `MODEL_OOM` from the RAM guard.

### 5.2 Catalogue schema additions (additive, `version` stays 1)
On each `models[]` entry (all optional; v1 parsers ignore them): `licence` (SPDX; one-click only for allow-listed `Apache-2.0`, `MIT`), `publisher` (`model-author` | `llama.cpp-org` | `third-party-quantiser`, shown in UI), `params`, `deviceClasses` (`watch`, `phone`, `tablet`, `handheld`, `laptop`, `desktop`), `oneClick` `{starterFor: [classes], order}`, `chatTemplate` (`gguf-embedded` or family fallback), `minRamBytes`, `ciOnly` (bool). On each `files[]` entry: `revision` (40 hex, must equal the one in `url`), `format` (`gguf` only), `kvBytesPerToken`. Rules: `url` must contain `/resolve/<40-hex revision>/` (never `/main/`); `minRamBytes >= bytes + 4096*kvBytesPerToken + 300 MiB` (benchmark.md section 4.4 fit rule; `watch` class safety 600 permille, an assumption). Real values ship as a compiled-in starter fixture `fixtures/catalogue.starter.v1.json` (mirrored into the Swift bundle). The existing `fixtures/catalogue.v1.json` contains a fake Llama-70B sha and must never feed one-click. A downloaded file is accepted only if its sha256 equals the compiled-in pin (or, for a remote-only model, the remote entry's pin).

One-click flow (all platforms): consent sheet (bytes, licence, every host including the CDN redirect host, Wi-Fi only by default, free storage, fit rule) -> `egress: download` ledger row before the first byte and one per HTTP request/redirect hop -> resumable download to app-private storage (Android WorkManager, JVM downloader on desktop/UT, background URLSession on iOS, foreground URLSession or WatchConnectivity `transferFile` from the iPhone on watchOS, ledgered as `peer` both sides) -> streaming sha256 -> atomic move -> load + the conformance smoke -> "Verified on this device" with evidence level, engine commit, backend, tok/s. Offline import accepted only on a sha match. CI: `catalogue-live.yml` weekly HEADs every URL and fully hashes files up to 1 GB; larger files hashed once by the owner (NOV).

### 5.3 Watch feasibility (estimates, every row NDV)
SmolLM2-135M-Instruct Q4_K_M is 105 MB of weights; KV around 9 KB/token (to be confirmed from the model config), so about 125 MB at 2k context plus runtime. SmolLM2-360M Q8_0 is 386 MB, feasible on 1.5-2 GB Wear OS watches and plausible on recent Apple Watches. Per-app memory limits of watchOS and Wear OS are unpublished; the watch quick bench measures them.

### 5.4 Starter models (all HEAD-checked by the judge 2026-12-08; sizes and sha256 are HF `x-linked-size`/`x-linked-etag`, NOT HASHED BY US until `catalogue-live` runs; Qwen3 rows also equal the benchmark.md section 4.2 pins)
URL form: `https://huggingface.co/<repo>/resolve/<revision>/<file>`.
| id | repo @ revision | file | bytes | sha256 | licence / publisher | classes (one-click default *) |
|---|---|---|---|---|---|---|
| stories260k (CI only) | `ggml-org/models-moved` @ `499bc8821c6b12b4e53c5bffcb21ec206f212d81` | `tinyllamas/stories260K.gguf` | 1,185,376 | `270cba1bd5109f42d03350f60406024560464db173c0e387d91f0426d3bd256d` | llama2.c TinyStories weights, licence not verified (OD-15); never one-click | CI |
| stories15m (CI only) | same | `tinyllamas/stories15M-q4_0.gguf` | 19,077,344 | `66967fbece6dbe97886593fdbb73589584927e29119ec31f08090732d1861739` | same | CI |
| smollm2-135m-instruct-q4km | `bartowski/SmolLM2-135M-Instruct-GGUF` @ `09816acd5d99df7be770d85ea30822623dab342c` | `SmolLM2-135M-Instruct-Q4_K_M.gguf` | 105,454,432 | `2e8040ceae7815abe0dcb3540b9995eaa1fa0d2ca9e797d0a635ae4433c68c2d` | Apache-2.0, third-party quantiser (OD-11) | Apple Watch * |
| smollm2-135m-instruct-q8 | same | `SmolLM2-135M-Instruct-Q8_0.gguf` | 144,811,360 | `5a1395716f7913741cc51d98581b9b1228d80987a9f7d3664106742eb06bba83` | same | watch |
| smollm2-360m-instruct-q8 | `HuggingFaceTB/SmolLM2-360M-Instruct-GGUF` @ `593b5a2e04c8f3e4ee880263f93e0bd2901ad47f` | `smollm2-360m-instruct-q8_0.gguf` | 386,404,992 | `48ab3034d0dd401fbc721eb1df3217902fee7dab9078992d66431f09b7750201` | Apache-2.0, model author | Wear OS *, watch stretch, CI instruct smoke |
| qwen2.5-0.5b-instruct-q4km | `Qwen/Qwen2.5-0.5B-Instruct-GGUF` @ `9217f5db79a29953eb74d5343926648285ec7e67` | `qwen2.5-0.5b-instruct-q4_k_m.gguf` | 491,400,032 | `74a4da8c9fdbcd15bd1f6d01d621410d31c6fc00986f5eb687824e7b93d7a9db` | Apache-2.0 | phone-low |
| qwen3-0.6b (T0) | `Qwen/Qwen3-0.6B-GGUF` @ `23749fefcc72300e3a2ad315e1317431b06b590a` | `Qwen3-0.6B-Q8_0.gguf` | 639,446,688 | `9465e63a22add5354d9bb4b99e90117043c7124007664907259bd16d043bb031` | Apache-2.0 | phone, Ubuntu Touch * |
| qwen3-1.7b (T1) | `Qwen/Qwen3-1.7B-GGUF` @ `90862c4b9d2787eaed51d12237eafdfe7c5f6077` | `Qwen3-1.7B-Q8_0.gguf` | 1,834,426,016 | `061b54daade076b5d3362dac252678d17da8c68f07560be70818cace6590cb1a` | Apache-2.0 | phone *, tablet *, Intel Mac * |
| smollm2-1.7b-instruct-q4km | `HuggingFaceTB/SmolLM2-1.7B-Instruct-GGUF` @ `2d4a76a30b4af41ecd395c35725ac11688d4cfe4` | `smollm2-1.7b-instruct-q4_k_m.gguf` | 1,055,609,536 | `decd2598bc2c8ed08c19adc3c8fdd461ee19ed5708679d1c54ef54a5a30d4f33` | Apache-2.0 | phone, tablet |
| qwen3-4b (T2) | `Qwen/Qwen3-4B-GGUF` @ `bc640142c66e1fdd12af0bd68f40445458f3869b` | `Qwen3-4B-Q4_K_M.gguf` | 2,497,280,256 | `7485fe6f11af29433bc51cab58009521f205840f5b4ae3a32fa7f92e8534fdf5` | Apache-2.0 | tablet 8 GB+, handheld/Deck *, laptop * |
| qwen3-8b (T3) | `Qwen/Qwen3-8B-GGUF` @ `7c41481f57cb95916b40956ab2f0b139b296d974` | `Qwen3-8B-Q4_K_M.gguf` | 5,027,783,488 | `d98cdcbd03e17ce47681435b5150e34c1417f50b5c0019dd560e4882c5745785` | Apache-2.0 | desktop *, Apple-silicon Mac * |
| qwen3-14b (T4) | `Qwen/Qwen3-14B-GGUF` @ `530227a7d994db8eca5ab5ced2fb692b614357fd` | `Qwen3-14B-Q4_K_M.gguf` | 9,001,752,960 | `500a8806e85ee9c83f3ae08420295592451379b4f8cf2d0f41c15dffeb6b81f0` | Apache-2.0 | desktop 24 GB+ |
| qwen3-embedding-0.6b | `Qwen/Qwen3-Embedding-0.6B-GGUF` @ `370f27d7550e0def9b39c1f16d3fbaa13aa67728` | `Qwen3-Embedding-0.6B-Q8_0.gguf` | 639,150,592 | `06507c7b42688469c4e7298b0a1e16deff06caf291cf0a5b278c308249c3e439` | Apache-2.0 | phone and up (bench T-embed) |
Qwen3-32B (T5) stays a bench pin only (benchmark.md section 4.2; not re-checked). Gemma (incl. `ggml-org/gemma-3-270m-it-GGUF`) and Llama-licensed files are excluded from one-click (OD-10 licence rule). Hugging Face redirects to a CDN host (`*.hf.co`); that host goes on the consent sheet and in ledger rows, and may change.

## 6. S3: pairing, mesh, cloud members, load balancing
- Promote `lab/mesh-proto` (wire, PairCrypto, PairingFsm, QrUri, MeshTls, FrameCodec, session ledger rows), `lab/mesh-router`, `lab/mesh-policy`, `lab/ledger-model` and `lab/manifest` into pure-JVM root modules `:core:mesh`, `:core:mesh-router`, `:core:manifest` (D23(a) sign-off; brief section 4 table amended in the same commit; `jvmTest` count only grows; the lab copy keeps a byte-equality check until retired). Consumers: Android `:mesh-android` (Conscrypt; W08 hostile-handshake suite must pass on the emulator before any listener ships), desktop node-core and the UT `ut-host` (JSSE 17/21, already S-A9 tested). Swift `apple/AsomMesh` (Network.framework + swift-certificates pinned verifier; `SecTrust` is not the verifier) is requester-only and must pass the same W04/W05/W08 vectors via `lane_diff.py`.
- Pairing: QR (`asom-pair:` URI, `k` = SPKI pin) + SAS commit-before-reveal, 120 s window, consent on both sides, T5 defaults (`routeEnabled=false`, separate unchecked borrow/lend/status boxes). Show QR: desktops, Wear (no camera), Ubuntu Touch; scan: phones/tablets (CameraX + zxing-core, AVFoundation, UT camera policy group); desktop-to-desktop: paste the URI. Apple Watch is not a mesh peer (watchOS restricts Network.framework sockets, TN3135, fairly confident): it is the iPhone app's own UI caller over WatchConnectivity (`self-ui:watch`, IC-4(b) extension, OD-12), ledgered as `peer` on both ends.
- Underlay: confirmed-LAN direct only, listener bound to user-confirmed interfaces, opt-in, on TCP 11436 (D8(c)); Headscale (D8(b)) after the owner provisions it. The v1 API stays on `127.0.0.1:11435`. Mesh traffic exists only under Amendment 3 (AD-2), egress class `peer`, every frame-level session event ledgered on both nodes.
- Cloud members: each node models its own configured providers (keys on that node only) as CLOUD members: capability from the catalogue, liveness from `CooldownRegistry`, speed from `LatencyTracker`/`CloudRateTracker`. Shown with a cyan square + "cloud - <provider>"; sovereign members violet circle/diamond + "this device" / "peer - <alias>". Keys never cross the mesh; a peer never relays to the cloud (R6). Keyless nodes (watches, Ubuntu Touch, iOS before OD-7) reach cloud only through their own keys, so not at all by default (OD-9).
- Load balancing: router.md `plan()` unchanged and deterministic: hard filters (pairing scope, model offered, numerics not failed, memory fit, per-app cloud ban) -> integer estimator E0-E12 -> score S1 time + S2 battery + S3 heat + S4 locality + S5 quant/rank + S6 staleness -> 1-in-4 cap for UNVERIFIED claims, ClaimTracker discount, D35(a) DISCARD_COLD -> cloud merge per policy (`auto`, `fastest`, `cheapest`, `best-reasoning`, `local-only` = SELF only). Spreading comes from the E3 queue term `max(peer estStartMs, ownReservationsMs(n))`: each placement reserves its estimated total time on that node until `INFER_END`, so concurrent requests go to the node with the earliest estimated finish. Divisible work (bench sweeps, embedding batches, multi-document summaries) goes through a new `MeshScheduler`: chunks of at most 10 s estimated work, longest-first, each next chunk to `argmin(reservedMs(n) + estChunkMs(n))`, `priority: batch` admitted only when no interactive work is queued, re-planned after every completion. Lender side: single-flight FIFO with round-robin per requester; `INFER_DECLINE` carries `estStartMs`. Attempt FSM: at most 3 peer attempts within 6 total, breaker 30 s to 15 min, no hedging, no split generation. Echo headers and ledger rows come from the same `RouteRecord` (Invariant 9).
- Contract additions (additive; the directive is sign-off per roadmap section 14.10, each value still recorded in section 8): `X-Asom-Egress: peer` and `local`, `X-Asom-Served-By: peer:<alias>/<model>` and `local:<model>`, `owned_by: asom-peer` / `asom-local`, `X-Asom-Failover: peer-unavailable|peer-lost`, error `MESH_STREAM_INTERRUPTED`, ledger `sessionId` column (D34(a)). No new endpoints.
- CI proof (E5, `mesh-e2e.yml`): JVM x3 in network namespaces on `ubuntu-24.04` (pair, 60 mixed requests, placement counts equal an offline replay of `plan()`, ledger rows match on both ends, kill mid-stream -> `MESH_STREAM_INTERRUPTED` + failover, revoke -> next frame refused, tcpdump shows only peer and mock-provider flows); JVM <-> Android emulator via `10.0.2.2` (Conscrypt <-> JSSE + W08); JVM <-> iOS simulator on `macos-26`; paired iPhone + watch simulators for WatchConnectivity; P4 mock OpenAI-compatible server as the cloud member (real keys NOV).

## 7. S4: benchmark app
- Shape: a Bench screen in every app (D7(a)), same binary and node key, plus an Android `activity-alias` launcher entry "ASOM Bench" and a desktop `asom bench` CLI. iPhone runs the bench for itself (OD-13; it never lends). "Pairing with the benchmark app" is therefore in-process: results are signed by the node key and travel in its capability manifest.
- Pipeline: bench-core / AsomBenchCore -> `asom.bench/1` -> manifest signed ES256/DSSE (`:core:manifest`, `AsomManifest`) -> plain-text report `asom.text/1` rendered from the same data -> first share to paired peers after a view-first owner approval (Amendment 3), then automatic to paired nodes with `manifest` scope only, never content -> requester priors capped by observation (ClaimTracker M08; observations replace priors). No public upload (P7 sink is OWNER-FILL).
- Task set (validity checks are pass/fail sanity gates, never quality scores or leaderboards, per benchmark.md section 3.4; plans chosen by the fit rule): B-load cold/warm (bytes/ms, feeds E2); B-pp `pp512@d0` + TTFT (`pp128` on watch); B-tg `tg128@d0`, `tg128@d2048` (`tg32` on watch); B-nll `nll1024` numerics sanity; B-sustain 15 s windows to plateau (onset, plateau; 60 s windows on watch); B-energy 5 min unplugged, opt-in, battery plan; T-chat 5 fixed prompts through the real chat template and the real local server path on `127.0.0.1:11435` where one exists (end-to-end TTFT, p50/p90); T-summarise 1k-token public-domain passage to at most 128 tokens (latency; valid if non-empty, ends with EOS, within the bound); T-extract GBNF-constrained JSON (valid if it parses with all keys); T-embed 256 sentences on Qwen3-Embedding-0.6B (sentences/s; cosine against stored reference vectors as a sanity gate); T-mesh T-chat placed through `plan()` on each paired peer (observed vs claimed, feeds ClaimTracker); T-cloud one tiny fixed prompt per configured provider, explicit, payload and cost shown first (feeds LatencyTracker); BW watch quick plan (B-tg + 5 fixed prompts on SmolLM2-135M/360M, 3 reps, stop at the first thermal warning, peak RSS). MLPerf is never self-stamped (roadmap section 14 item 4).
- CI proof: the `ci` plan on every runner, emulator and simulator with stories15M and SmolLM2-360M under the VIRTUALIZED banner; cross-lane verification (JVM verifies Swift manifests and the reverse); `mesh-e2e` asserts a freshly published peer manifest changes the requester's `plan()` order as the estimator predicts.

## 8. Order, gates and integration
"In order" is read as build-complete order (OD-4): S(n+1) starts when S(n) is green in CI with its device checklist written; device rows close in parallel.
| Step | CI gate | Device gate (owner; NDV until run) |
|---|---|---|
| S1 | every lane green with E2/E3 screenshots; `check_hyle.py --require all`; `cvd_check.py`; per-lane literal guards; `no_kmp` guard; `./gradlew jvmTest` count >= `ROOT_TEST_BASELINE`; re-pin commit | DV-S1: install, every screen, font specimen, badge glyph+label, grayscale readable, airplane mode shows no network attempt, Android/Wear no GMS |
| S2 | engine built per target; conformance on every lane (E3/E4); spike S2-W1 recorded either way; catalogue parser tests; one-click end to end on one runner per family | DV-S2: one-click of the class starter, ledger row before transfer, tampered file refused, airplane-mode answer with tok/s, governor visible |
| S3 | `mesh-e2e` E5, W08 on JSSE/Conscrypt/Network.framework | DV-S3: QR+SAS pairing, wrong SAS refused, burst spreads, lender unplugged mid-stream fails over, revoke, packet capture |
| S4 | cross-lane manifests, prior-change assertion | DV-S4: standard plan, report equals manifest text, peer prior changes, observation replaces claim |

Integration steps owned by the integrator (not by any S1 package): one re-pin commit after the Android package merges (`lab/LAB_BASE_SHA`, `desktop/DESKTOP_BASE_SHA`, `ubuntu-touch/UT_BASE_SHA`, one ERRATA row each in `lab/`, `desktop/`, `ubuntu-touch/`, plus any `ROOT_TEST_BASELINE` bump, with `lab/tools/isolation.sh` output in PROGRESS.md); flip `check_hyle.py --require` to all six fragments in `hyle-vendor.yml`; add the new workflows to `desktop/tools/check_workflows.py` DEFAULT; a separate reviewed commit pinning existing `ubuntu-latest` jobs (`ci.yml`, `lab.yml`, `apple-ios.yml`, `ubuntu-touch.yml`, `cleanup-artifacts.yml`, `desktop-macos.yml`) to `ubuntu-24.04` because `ubuntu-latest` is now 26.04 (Qt 5.15 apt packages at risk), followed by its own re-pin (ci.yml is protected); extend `cleanup-artifacts.yml` to the new artifact names; replace `apple-ios.yml`'s hard-coded "iPhone 17" with the picker; commit this file as `docs/design/program/ARCHITECTURE.md`; write PROGRESS.md gate entries with real run URLs.

## 9. Owner decisions (blocking ones marked), acting defaults
See the acting_decisions list delivered with this file; ids OD-1 to OD-16. Blocking for S1 build: none (OD-1 and OD-8 proceed on their acting defaults). Blocking for device closure: OD-2, OD-3. Blocking for S3 shipping: OD-5 (AD-2/D8/D3/D12.x/D5/D23/D34).

## 10. Risks
- watchOS engine (no xcframework slice, no Metal, arm64_32 ILP32 unproven; simulator runs arm64 only) - spike S2-W1, fallback relay through the iPhone.
- Compose for Desktop reverses PLATFORM_PLAN P8 / design section 3.5 (OD-1); fallback is Design 1's native-first desktop after D23/D25 (+ weeks).
- Wear emulator image id (about 75%) and boot on hosted runners; Wear devices with 32-bit userspace; Wear Data Layer forbidden (GMS) so watch-phone traffic is IP only.
- Hyle has no complete OFL text (OD-6); Hyle's Swift token file was never compiled by its author; a defect must be fixed upstream and re-vendored, never locally.
- `ubuntu-latest` moved to 26.04: existing workflows may break before the integrator pins them.
- Intel macOS lane ends around 2027; the matrix states the horizon.
- Model sha256 values are HF-reported until `catalogue-live` hashes them; third-party quantiser for the Apple Watch default.
- Metal and GPU paths are untested on hosted VMs; simulator and VM numbers are not device performance.
- Every root or `app/` change shifts the isolation pins; a missed re-pin fails three workflows.
- CI cost and Actions storage (emulators, simulators, two macOS architectures, Windows arm64, model caches).
- "Verified on every device" cannot be met by CI; some classes may have no owner hardware (UT 24.04 device, Intel Mac, watches).

## 11. Corrections to the input designs
1. Design 2 `catalogue version: 2` -> rejected by `CatalogueParser` (`version != 1`); keep 1 with optional fields.
2. Design 2 CMP 1.7.3 -> no `desktop-jvm-windows-arm64` before 1.8.0; pin 1.8.2.
3. All designs: CMP needs `androidx.*` JVM artifacts from Google Maven; `desktop/settings.gradle.kts` must add a filtered `google()` repository.
4. All designs: Hyle's `OFL.txt` is a placeholder.
5. Design 1: desktop thin clients are blocked by D23/D25; in-process UI avoids the blocker.
6. Design 3: llama.cpp as a git submodule contradicts roadmap v2 P1 (lock + CI fetch); font renaming into `res/font` is unnecessary (assets keep names).
7. Design 3 B6 "accuracy" and Design 2 "required keywords": kept only as pass/fail validity gates, not scores.
8. Design 2 moving `HyleTokens.kt` out of `app/` and sharing Compose sources across builds: rejected (isolation law, KMP-in-spirit).
9. Runner facts re-checked today (section 0); Design 2's "not checked, 75-80%" on `macos-15-intel` is now confirmed present.
