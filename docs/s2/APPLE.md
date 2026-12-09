# S2 on Apple: one-click models (package `s2-apple-app`)

Status: **UNVERIFIED, CI not yet run.** The authoring container has no Swift, no Xcode and no Apple SDK. Every Swift file,
every XCUITest and `.github/workflows/apple-models.yml` were written and reviewed but never compiled or executed. What did
run where it was written is listed under "What ran here". Nothing below is device evidence: every Apple device row is
NEEDS-DEVICE-VALIDATION until the owner supplies an Apple Team ID (OD-2).

## What was built

| Path | Purpose |
|---|---|
| `apple/AsomModels/` | SwiftPM package (tools 6.0, Swift 5 language mode; iOS 17, macOS 14, watchOS 10; builds on Linux). Catalogue DTOs, `OneClickCatalogue`, `RamRule`, `DeviceProfile`, `ModelFit`, `ModelLayout`, `ModelStore`, `AsomLedger`, and `Download/` (the foreground downloader). |
| `apple/App/Shared/ModelsController.swift`, `ModelScreens.swift`, `DeviceProbe.swift` | The one controller, the Models / consent / progress / Try / Ledger screens, the device profile (`os_proc_available_memory()` as `availableAppBytes`). |
| `apple/App/Resources/catalogue.starter.v1.json` | Byte-for-byte copy of `fixtures/catalogue.starter.v1.json` (guard rule R6). |
| `apple/App/UITests/OneClickE2EUITests.swift` | The one-click end to end (skipped unless `ASOM_E2E=1`, so the unedited S1 workflow stays green). |
| `apple/App/ci/check_apple_hyle.py` (R5 rewritten, R6 added), `evidence_models.py`, `e2e_result.py` | Guard and CI helpers, each with a self-test. |
| `.github/workflows/apple-models.yml` | linux-swift, guard, swift-macos, s1-compat, ios-e2e, watch-e2e, device-builds. |

Screens: Models (starter, fit and reasons, bytes, licence, publisher, a "third-party build" label for bartowski; CI-only
models only in a DEBUG build launched with `-asomAllowCiOnly YES`, never in Release), consent (bytes, licence, hosts
`huggingface.co` and the `*.hf.co` CDN, checksum source, "Wi-Fi only (cellular off)" default on, free storage, fit),
progress / cancel / resume / remove, "Load & verify" (the Swift `EngineConformance` twin: C2, C3, C7; prints commit, backend,
tok/s, and `SIMULATOR` under `targetEnvironment(simulator)`), Try (streamed tokens, LOCAL badge), Status (`EngineInfo`
including `absent`), Ledger (the real rows), About (llama.cpp MIT, model licences). `AsomLlama.suspendGPU()` is called on
`willResignActive` (iOS) and when the scene goes inactive (watchOS). No server on Apple (OD-S2-1). No keys (OD-7). No signing (OD-2).
No WatchConnectivity (OD-S2-3). No telemetry SDK.

## D-S2-6: a foreground default-session data task, and what that costs

The iOS one-click path is `URLSession(configuration: .default, delegate: transfer, ...)` with a data task, never a background
session. A background `URLSession` follows redirects without calling `willPerformHTTPRedirection`, delivers no data
callbacks and resumes through `resumeData`, so per-hop ledger rows, the host allow-list, a streaming sha-256 and `Range`
resume would be impossible. The delegate enforces the fail-closed order:

1. `willPerformHTTPRedirection`: the hop's row is written synchronously, then https and the host allow-list are checked, then
   the completion handler gets the next request. A row that cannot be written means `completion(nil)`, cancel, `ledgerUnavailable`.
2. `didReceive response`: the 200 / 206 row is written, then `completionHandler(.allow)`. URLSession delivers no body callback
   before that.
3. `didReceive data`: streaming sha-256 and append to `weights.gguf.part`. At the end: size check, sha check, atomic move
   (`replaceItemAt`), then `verified.json`.
4. Resume is a NEW request to the ORIGINAL url with `Range: bytes=<part>-` (it re-redirects and writes new rows). A 206 is
   accepted only when its `Content-Range` starts at the part length; 416 and a bad start restart once from zero.

**Suspension behaviour (the honest cost).** A foreground transfer does not survive the app leaving the foreground for long.
On iOS the transfer is wrapped in `UIApplication.beginBackgroundTask` for a few seconds of grace (typically up to about 30 s).
When that expires, or when the app is suspended, the task is cancelled, the `.part` file is kept and the Models screen shows
"Partial download ... resume". The owner taps Resume when back and the transfer continues by `Range`. A 1 GB model on a slow
link therefore needs the app kept open. watchOS has no background grace at all and behaves the same. This was accepted
in D-S2-6 as the price of per-hop ledger rows.

**Wi-Fi only.** The toggle (default on) sets `allowsCellularAccess`, `allowsExpensiveNetworkAccess` and
`allowsConstrainedNetworkAccess` to false together; with it off all three are true. `allowsExpensiveNetworkAccess` alone is
not Wi-Fi-only, which is why the consent label says "Wi-Fi only (cellular off)". The two Apple-only flags are compiled with
`#if canImport(Darwin)`.

## Guard rules (apple/App/ci/check_apple_hyle.py)

R5: networking APIs stay banned in `apple/App` Shared, iOS, Watch, Tests, UITests and in `apple/AsomModels/Sources` outside
`apple/AsomModels/Sources/AsomModels/Download/`. Inside `Download/`: R5a every `URLSession(` goes through the ledgered delegate
(`URLSession(configuration: X, delegate: transfer, ...)`) and a `LedgeredTransfer: URLSessionDataDelegate` class exists, no
`URLSession.shared`; R5b no `URLSessionConfiguration.background`, no `backgroundSessionConfiguration`, no
download/upload/webSocket tasks, no completion-handler `dataTask`, no async `data(from:)`; R5c WatchConnectivity banned
everywhere. R6: the bundled catalogue equals the fixture. The old negative controls are kept and one was added per new rule.

## Evidence per target

Levels: E0 logic / guard, E1 unsigned build, E3 SIMULATOR. A cell stays `pending` until a hosted run is seen.

| Target | Job | What it must show | Level | Result |
|---|---|---|---|---|
| Linux (logic) | `linux-swift` | parser, fit vectors equal to Kotlin, 302 then 200 row order, no body before its row, resume by Range, tamper refusal, unlisted host refusal, ledger failure blocks the transfer | E0 | pending |
| macOS (logic) | `swift-macos` | same tests with CryptoKit and the Darwin `URLSession` (Wi-Fi flags) | E0 | pending |
| Guard | `guard` | R1 to R6, self-tests, fixture `cmp` | E0 | passed here (see below), hosted run pending |
| S1 compatibility | `s1-compat` | no Artifacts: engine resolves as a stub, app builds and the tour passes, "No local engine in this build" | E3 SIMULATOR | pending |
| iPhone | `ios-e2e` | stories15m: consent, real Hugging Face download via the foreground task, VERIFIED, Load & verify, Try "Once upon a time" non-empty, Ledger >= 2 download rows (302 huggingface.co, 200 `*.hf.co`) written before body bytes, tamper refused, screenshots | E3 SIMULATOR | pending |
| iPad | `ios-e2e` | same on the newest iPad simulator | E3 SIMULATOR | pending |
| Apple Watch | `watch-e2e` | stories15m download, verify and Try non-empty on the newest Apple Watch simulator via the DEBUG auto-run hook (not a proven one-click UI path; see below) | E3 SIMULATOR | pending |
| Device slices | `device-builds` | generic iOS and watchOS builds, unsigned | E1 | pending |

The watch run has no XCUITest target. It launches the DEBUG build with `-asomAllowCiOnly YES -asomAutoRun stories15m`; the app
downloads, verifies, loads and generates, then prints `ASOM_E2E_RESULT {json}` and `ASOM_E2E_DONE` to stderr, which
`simctl launch --console` captures and `apple/App/ci/e2e_result.py` judges. The hook exists only under `#if DEBUG`.

**Fit gate is bypassed on the watch run.** `stories15m` is not watch-class (its deviceClasses are phone, tablet, handheld, laptop,
desktop), so on the watch `ModelFit` reports `fit.ok == false` and the consent screen disables Download. The auto-run hook calls
`ModelsController.download(entry)` directly and skips that gate; the result JSON records `fitOk`, `fitReasons` and
`fitGateBypassed`. The run therefore proves only download, verify and inference on the watch simulator, not a one-click UI
flow a watch user could perform. The watch-class starter is `smollm2-135m-instruct-q4km`.

### S2-W1 outcome for the Apple Watch

**Not known yet.** It is decided by `apple/AsomEngine` (`build_watch.sh`, spike S2-W1) in the first hosted run. This package
handles both outcomes and records which one happened, never conflating the two blocks:

* `BLOCKED(watchOS simulator runtime missing)`: no watchOS runtime on the image even after `xcodebuild -downloadPlatform watchOS`.
  Not an S2-W1 failure; the S2 gate is not met for watchOS.
* `BLOCKED(S2-W1)`: the engine slices did not build (or the simulator inference did not pass). `EngineInfo.present` is false, so
  Try on the watch says "Local inference on Apple Watch is not available in this build (S2-W1)" while download, verify and the
  ledger still work (OD-S2-3). The job proves the download (302 `huggingface.co`, 200 `*.hf.co`, VERIFIED) and writes the
  BLOCKED evidence line. **The S2 gate for watchOS is then NOT met.** The WatchConnectivity relay is deferred to S3 (D-S2-5).

The watch starter is `smollm2-135m-instruct-q4km` (OD-11 label). The watch fit uses 600 permille of RAM and the per-app
`os_proc_available_memory()` limit and is **unvalidated against jetsam limits** until a device run.

## DV-S2 device rows (owner, NEEDS-DEVICE-VALIDATION, pending OD-2)

| Row | Device | Steps | Status |
|---|---|---|---|
| DV-S2-iPhone | an iPhone | one-click the starter on Wi-Fi; Load & verify shows a Metal backend and tok/s; Try streams tokens; leave the app mid-download and see Partial / Resume work; in **airplane mode** Try still answers with tok/s; Ledger shows the hops of the download and a `local` row per Try | NDV |
| DV-S2-iPad | an iPad | the same, landscape and portrait | NDV |
| DV-S2-Watch | an Apple Watch | the watch starter downloads over Wi-Fi; if S2-W1 passed, Load & verify and Try answer, in **airplane mode** too; watch fit vs jetsam observed; if S2-W1 is BLOCKED, the unavailable screen shows and nothing else is claimed | NDV |

Wi-Fi-only on a device (cellular refused with the toggle on) and thermal behaviour are part of these rows.

## Deviations and decisions made here

* **Swift language mode.** `AsomModels` builds in Swift 5 language mode and the two app targets and their test bundles are set
  to `SWIFT_VERSION 5.0` (S1 had the app targets on 6.0). The new code could not be compiled where it was written and strict
  concurrency diagnostics on first contact would only hide real errors. Revisit after the first green run. The public API
  stays `Sendable`-annotated.
* **swift-crypto only on Linux, decided by the manifest.** `Package.swift` appends the dependency under `#if os(Linux)`
  (the manifest is evaluated on the host), so `xcodebuild` never resolves a remote package and the app links only CryptoKit.
* **`RamRule` name clash.** Both `AsomEngine` and `AsomModels` export `RamRule`; app code qualifies `AsomModels.RamRule`.
* **Evidence helper.** `apple/App/ci/evidence_models.py` writes `workflow: "apple-models"`, step S2; the engine's helper hard-codes
  its own workflow name and may not be edited here. As in the engine package, `tools/evidence/matrix.py` at this base does not
  accept level `BLOCKED` or platforms `apple` and `linux-x86_64`; the integrator filters those lines or extends matrix.py.
* **S1 UI test markers changed.** Models, Ledger and Status no longer carry the step-1 placeholder lines, so
  `ScreenTourUITests` was updated; the S1 workflow runs the new tour unedited.
* **No Keys screen, no upload, no analytics.** Egress is a model download the owner started; every hop is a ledger row, and a
  row that cannot be written stops the transfer.
* **Ledger.** `AsomLedger` writes `RouteRecord` field names, fsyncs before returning and throws on failure. `egress` is written
  lowercase; the reader accepts the uppercase form kotlinx writes. The cross-lane test parses two rows produced by the JVM
  lane (`Tests/AsomModelsTests/Resources/PROVENANCE.md`).

## What ran here (2026-12-09, Linux container, no Swift)

* `python3 -I apple/App/ci/check_apple_hyle.py --selftest` and the real run: pass, including the new R5a, R5b, R5c and R6 negative controls.
* `pick_sim.py`, `evidence.py`, `evidence_models.py`, `e2e_result.py` self-tests: pass.
* `sha256sum` of `fixtures/catalogue.starter.v1.json` and `apple/App/Resources/catalogue.starter.v1.json`: identical.
* YAML parse of `apple-models.yml` and `project.yml`.
* The JVM lane produced `kotlin_route_records.jsonl` (real `toRouteRecord` output) for the cross-lane ledger test.

Not run: `swift build`, `swift test`, XcodeGen, every `xcodebuild`, every simulator, the real download, any inference, actionlint.
