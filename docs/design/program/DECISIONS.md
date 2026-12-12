# Program decisions for the 2026-12-08 directive (S1 to S4)

Status: acting defaults adopted by the session so work can proceed (owner standing delegation, roadmap §14 item 8); each is submitted for owner ratification. 'Blocking' means a device item cannot close without the owner, not that building stops.

| ID | Question | Acting default | Blocks device closure |
|---|---|---|---|
| OD-1 | May the macOS/Windows/Linux UI be Compose for Desktop built on kotlin("jvm") with the Compose compiler plugin only (no kotlin("multiplatform"), no org.jetbrains.compose Gradle plugin, no expect/actual, no shared source with app/)? This reverses PLATFORM_PLAN P8 and mesh design section 3.5. | Yes, proceed under a no_kmp guard; CMP 1.8.2, in-process with desktop/node-core. If refused: native-first desktop (SwiftUI on macOS, WinUI 3, GTK4) as thin clients after D23/D25, with desktop/app-ui retired. | no |
| OD-2 | Apple Team ID / signing route (D22) for iPhone, iPad, Apple Watch and Mac device runs. | Simulators and unsigned builds only; owner may use a free personal team (7-day provisioning) to run the DV checklists; all Apple device rows stay NEEDS-DEVICE-VALIDATION until then. | yes |
| OD-3 | Which devices does the owner actually have (Wear OS watch model and ABI, Apple Watch model, Intel Mac, Windows on ARM, an Ubuntu Touch 24.04 device; the OnePlus 6 is on 20.04)? | Build and CI-test every class; every class without hardware stays NDV in docs/VERIFICATION_MATRIX.md; no 20.04 Ubuntu Touch build. | yes |
| OD-4 | Does 'do these in order' mean each step must be device-validated before the next starts, or build-complete in CI? | Build-complete order: S(n+1) starts when S(n) is green in CI and its device checklist is written; device rows close in parallel. | no |
| OD-5 | Ratify AD-2 (Amendment 3, peer egress class), D8 underlay, D3 and D12.0-D12.6 header values, D5(b), D23(a) promotion of lab modules into :core:mesh/:core:mesh-router/:core:manifest, D34(a) sessionId column. | Approve as recommended; S3 first release is confirmed-LAN direct only with an opt-in, interface-scoped listener on 11436; Headscale later; the v1 API stays on 127.0.0.1. | yes |
| OD-6 | Hyle ships no complete OFL 1.1 text (fonts/HyleDeco/OFL.txt is a placeholder). How is the licence text supplied for the vendored Hyle Grotesk Classic fonts? | Fix upstream in the Hyle repo (add the full OFL text) and re-vendor; until then lanes ship LICENSE-NOTE.txt verbatim and only UNSIGNED CI artifacts are produced; no distributed release carries the fonts. | no |
| OD-7 | D14 part A (non-Android UI equivalence) and part B (BYOK key holding on iOS and desktop: Keychain WhenUnlockedThisDeviceOnly, DPAPI, libsecret). | A: approved under AD-8. B: deferred past S1 (Keys only on Android in S1); decide before S3 cloud members on iOS/desktop. Watches and Ubuntu Touch never hold keys. | no |
| OD-8 | Ratify AD-8: changing app/ (and adding wear/) before v1 device validation. | Proceed as recorded; each app/ or root change is followed by the re-pin commit; nothing signed ships. | no |
| OD-9 | May a keyless node use a paired node's cloud keys (cloud relay through a peer, relaxing trust.md R6)? | No. Cloud members are per key-holding node; keys never cross the mesh. | no |
| OD-10 | Which model licences are allowed in one-click (Apache-2.0/MIT only, or also Gemma and Llama behind a licence screen)? (D37/D18) | Apache-2.0 and MIT only; Qwen3 is the bench default. | no |
| OD-11 | Allow a third-party quantiser (bartowski SmolLM2-135M-Instruct GGUF) for the Apple Watch chat default, given no first-party 135M-Instruct GGUF exists (HTTP 401)? | Allowed in the chat catalogue only, labelled 'third-party build', sha-pinned, never in a bench set; Wear OS defaults to first-party SmolLM2-360M. | no |
| OD-12 | Apple Watch as the iPhone app's own UI caller over WatchConnectivity (IC-4(b) extension) rather than a mesh peer; Wear OS as a standalone requester that never lends. | Approve. | no |
| OD-13 | D7 benchmark form and D24 sub (does the iPhone run the bench?), plus D30/D31/D32/D36 lane rulings. | Bench is a screen of each app plus an Android 'ASOM Bench' launcher alias and a desktop CLI; the iPhone benches itself (never lends); D30(a), D31(a), D32(b)/(b), D36(a). | no |
| OD-14 | D21: engine in-process JNI or a child process on JVM nodes. | (a) in-process JNI with the crash contract. | no |
| OD-15 | Licence of the TinyStories CI models (stories260K, stories15M) is not verified. | CI-only, never one-click; if unacceptable, CI uses SmolLM2-360M-Instruct (Apache-2.0) at higher CI cost. | no |
| OD-16 | Font family: Hyle Grotesk Classic, Hyle Grotesk Plus, or Archivo + JetBrains Mono (named in typography.json but not shipped by Hyle). PORTING_PLAN Q9. | Hyle Grotesk Classic (OFL-only, the Archivo-derived face) for UI; the platform monospace for mono. | no |
| OD-17 | CATALOGUE_URL is OWNER-FILL. | One-click uses the compiled-in fixtures/catalogue.starter.v1.json (real, HEAD-checked values); the remote catalogue may only add mirrors and models later. | no |
| OD-18 | The semantic pair violet #8E7BFF / cyan #35E0FF measures CIEDE2000 19.22 under deuteranopia simulation (Machado 2009, severity 1.0), below the design threshold of 20 (protan 23.65, tritan 26.63, normal 37.25; contrast on field.void 6.43:1 and 13.26:1). Keep the pair, change a colour upstream in Hyle, or set the threshold? | Keep the owner-fixed pair (Invariant 6 names it) with mandatory shape and label redundancy; the CI check reports the shortfall as a warning, not a failure, until the owner rules. | no |

## S1 build packages

### s1-hyle-guard

Platforms: cross-cutting (all lanes). Owned paths: `vendor/hyle/`, `tools/hyle/`, `tools/evidence/`, `docs/VERIFICATION_MATRIX.md`, `docs/DEVICE_CHECKLIST_S1.md`, `.github/workflows/hyle-vendor.yml`.

CI evidence: hyle-vendor.yml on ubuntu-24.04: guard (check_hyle.py selftest + real run), upstream byte comparison against Hyle f2d9d47 (or an explicit SKIPPED line), cvd_check selftest + measured table, matrix.py selftest; level E0, evidence lines uploaded as evidence-hyle-* artifacts.

### s1-android-wear

Platforms: Android phone, Android tablet, Wear OS. Owned paths: `app/`, `wear/`, `settings.gradle.kts`, `gradle/libs.versions.toml`, `.github/workflows/android-app.yml`.

CI evidence: android-app.yml: build-unit (assembleDebug, Robolectric Compose tests, lint, no-GMS policy, jvmTest without SDK) E1/E2; emulator-phone API 34 default x86_64 pixel_7 and pixel_tablet instrumented screen walk + screenshots E3 EMULATOR EVIDENCE; emulator-wear API 34 android-wear x86_64 E3 (or E2 if the image will not boot). Device rows DV-S1 stay NEEDS-DEVICE-VALIDATION.

### s1-apple

Platforms: iOS, iPadOS, watchOS. Owned paths: `apple/App/`, `.github/workflows/apple-app.yml`.

CI evidence: apple-app.yml: guard on ubuntu-24.04 (E0); macos-26 xcodegen + xcodebuild test on newest iPhone and iPad simulators with XCUITest screenshots (E3 SIMULATOR); watch unit tests + simulator launch + screenshot (E3 SIMULATOR); generic iOS and watchOS device builds unsigned (E1). Device rows NDV pending Apple Team ID.

### s1-desktop

Platforms: macOS arm64, macOS x86_64, Windows x64, Windows arm64, Linux x86_64, Linux aarch64 (Steam Deck). Owned paths: `desktop/app-ui/`, `desktop/settings.gradle.kts`, `desktop/ERRATA.md`, `.github/workflows/desktop-app.yml`.

CI evidence: desktop-app.yml: no-KMP guard (E0); Compose UI tests + --render-screens PNGs on ubuntu-24.04 (x86_64), ubuntu-24.04-arm (aarch64), windows-2025 (x64), windows-11-arm (arm64), macos-26 (arm64), macos-15-intel (x86_64), each arch-asserted (E2, CI hosted VM); macos-26-intel informational. Device rows NDV.

### s1-ubuntu-touch

Platforms: Ubuntu Touch. Owned paths: `ubuntu-touch/qml/`, `ubuntu-touch/assets/fonts/`, `ubuntu-touch/tests/`, `ubuntu-touch/CMakeLists.txt`, `ubuntu-touch/HYLE_VENDOR.json`, `ubuntu-touch/ERRATA.md`, `ubuntu-touch/tools/check_fonts.py`, `.github/workflows/ubuntu-touch-app.yml`.

CI evidence: ubuntu-touch-app.yml on ubuntu-24.04: font lock check (E0); qmltestrunner of the new pages against real Lomiri.Components under xvfb with page screenshots and FontLoader.Ready assertions (E2); arm64 click build containing the fonts (E1); the existing ubuntu-touch.yml jobs stay green. Device NDV.


## S2 decisions and deviations

Recorded by s2-foundation (wave 1) from the S2 plan, section 6. Status: acting defaults, each submitted for owner ratification.

| ID | Question | Acting default | Blocks device closure |
|---|---|---|---|
| OD-S2-1 | Where does inference run per host? | Desktop, Ubuntu Touch, Wear and Apple run the engine in-process with no 127.0.0.1:11435 listener (D23/D25 open). Android phone/tablet serves HTTP. engine-jvm proves the HTTP path on every desktop OS with AsomServer + LlamaLocalEngine in CI. | no |
| OD-S2-2 | `LOCAL_MODEL_ABSENT` as a dedicated error code? | Dropped; `MODEL_UNKNOWN` (404, "model not installed locally") is reused. The owner may ask for a dedicated code later (contract change, sign-off). | no |
| OD-S2-3 | What if spike S2-W1 (watchOS inference) fails? | The Apple Watch has download but no local inference and the S2 gate stays open: BLOCKED(S2-W1). The WatchConnectivity relay fallback (ARCHITECTURE 5.1) is deferred to S3. Recorded deviation. | yes |
| OD-S2-4 | RAM permille per class (assumption) | watch 600, phone/tablet 700, others 750 of total RAM. When the platform reports a per-app limit (watchOS `os_proc_available_memory`, Android `ActivityManager.MemoryInfo.availMem`), fit also requires `need <= availableAppBytes`. Watch fit is unvalidated against jetsam/LMK limits until a device run. | yes |
| OD-S2-5 | Wear OS network permission | Wear OS gains the INTERNET permission, used only after the owner taps Download. The S1 Wear DV posture "airplane mode shows no network attempt" becomes "no network attempt unless the owner taps Download". | no |

### Deviations from ARCHITECTURE

| ID | Deviation |
|---|---|
| D-S2-1 | Android `:engine-llama` becomes `:engine:jni` (pure JVM, shared with desktop/UT) + `:engine:android` (NDK build, opt-in). |
| D-S2-2 | The llama.cpp lock is commit + tree, not tarball URL + sha256 (codeload returns 403 in the sandbox; git tree hashes are content-addressed). `tools/engine/fetch_llama.py` verifies both. |
| D-S2-3 | The pin is `b12650`, not `b13085` (b13085 is under the 14-day rule). |
| D-S2-4 | `apple/AsomEngineWatch` is merged into `apple/AsomEngine` (SwiftPM forbids target paths outside the package root, and the Swift sources are shared). Each binary target is optional at manifest time with a stub fallback, so a failed S2-W1 does not break iOS/macOS resolution. |
| D-S2-5 | The WatchConnectivity fallback is deferred to S3. |
| D-S2-6 | iOS one-click uses a foreground default-session data task, not a background URLSession (background sessions do not call `willPerformHTTPRedirection` and cannot do per-hop rows, the allow-list, streaming sha or Range resume). |
| D-S2-7 | The fit uses the engine nCtx (2048; watch 1024), not the 4096 of benchmark.md 4.4 / ARCHITECTURE 5.2. `RamRule` is one function shared by fit, the catalogue `minRamBytes` validation and every engine RAM guard. |
| D-S2-8 | The catalogue-live hash threshold is 1 GiB (1,073,741,824 B), not "1 GB"; this hashes 9 files. The other 4 starters (qwen3-1.7b, 4b, 8b, 14b) stay `hf-reported` until the dispatch-only hash-large job or the owner hashes them. |
| D-S2-9 | Android packages native libs with `useLegacyPackaging=true` (extractNativeLibs) so the ggml DL CPU variants can be found on disk. |

Steam Deck correction: the Steam Deck is x86_64 (not aarch64) and is classed `handheld` via DMI; its starter is `qwen3-4b`.

## S3 decisions and deviations

Recorded by s3-mesh-core (wave 1) from the S3 plan, section 8. Status: acting defaults, each submitted for owner ratification. OD-5 (ratify Amendment 3, D8 LAN direct, D3, D12.0 to D12.6, D5(b), D23(a), D34(a)) is the existing blocking decision; it blocks S3 device closure.

### Owner decisions

| ID | Question | Acting default | Blocks device closure |
|---|---|---|---|
| OD-S3-1 | D25(a), IC-4(b): does `asom-node` start the owner control socket, with identity and trust verbs per S3_PLAN 4.7? | Approve. | yes (desktop CLI, loadgen and their device rows) |
| OD-S3-2 | OD-7 part B, IC-8 for desktops: do desktops hold BYOK keys? | Approve for desktops; iOS stays keyless. Storage: macOS Keychain ThisDeviceOnly (with the S-M3 limit), Windows DPAPI user scope (in-process entry only), Linux passphrase-wrapped file (weaker). Keys are entered only via the in-process Keys screen or the 4.7 tty handoff, never as socket frames. | yes (desktop cloud members) |
| OD-S3-3 | mDNS paired-locate. | **Not built in S3.** A parked feature (design OD-3, D12 deferral, T18). It needs its own owner ruling before any later step builds it; then `locKey` is derived only after approval and LOCATE gets a durable intent row before the first multicast packet of each window, failing closed. S3 address churn is handled by HELLO, last-known and user entry. There is no `locSeed`, `locKey`, `MdnsLite`, `LOCATE` or `MeshKind.LOCATE` in the code. | no |
| OD-S3-4 | `LEDGER_UNAVAILABLE`. | Mesh paths only. | no |
| OD-S3-5 | D42(b), an all-attempts-failed code. | No new code. | no |
| OD-S3-6 | AD-14 advice bounds. | Per S3_PLAN 4.5, including rule (6) reach monotonicity, with a dedicated advisor engine. | no |
| OD-S3-7 | Android lending. | The lend screen in PF mode, or opt-in while charging (requires "serve while locked", T9 cost stated). targetSdk 35. | no |
| OD-S3-8 | D45 network confirmation. | Every OS binds confirmation to a network fingerprint (S3_PLAN 4.6). Android's fingerprint is weak, hence a reconfirm on every new Network. The Windows rule is profile=private plus interfacetype. | no |
| OD-S3-9 | D43 constants, D44, and the new PROVISIONAL constants (S3_PLAN 4.1, 4.2). | Ratified together under D43. | no |
| OD-S3-10 | D17 iOS user-ordered providers. | As planned. | no |
| OD-S3-11 | Owner facts: the Debian version and the Surface architecture. | glibc >= 2.39 runs the S2 lib; CI tests debian:13 and probes debian:12. Both Surface builds ship. | no |
| OD-S3-12 | Apple Watch relay. | **Deferred.** WCSession may route through Apple's servers when the phone and watch are not directly connected, and the public API cannot tell; that would be an unledgerable, non-permitted egress. OD-12 also makes the watch the iPhone's own UI, not a peer. No relay in S3; the watch keeps its S2 behaviour. Owner ruling needed before any relay. | no |

### Deviations

| ID | Deviation |
|---|---|
| D-S3-1 | Promoted code proves equality with the lab by passing the same `lab/conformance` vectors in place. |
| D-S3-2 | *Withdrawn* (locKey derivation; locate not built). |
| D-S3-3 | `MeshPipeline` lives in `:core:mesh-router`. |
| D-S3-4 | Android uses the platform Conscrypt provider. |
| D-S3-5 | Each hosted multi-node test runs on one runner. |
| D-S3-6 | Test-only loopback exists only in JVM testkits (sentinel class plus `-Dasom.mesh.testLoopback=true`) and in the Swift test target (an `internal` initializer via `@testable import`). Every shipped artifact is checked for its absence. The Android APKs need no loopback at all (emulator `redir`). |
| D-S3-7 | Manifests before S4 carry either an S2-verify block or no results. |
| D-S3-8 | *Withdrawn* (`MeshKind.LOCATE`). |
| D-S3-9 | `X-Asom-Failover` is first emitted in S3 with the two mesh values. |
| D-S3-10 | The desktop leaf key is memory-only: regenerated at each node start (validity at most 14 days), signed by the NIK, never written to disk. Android keeps the leaf in Keystore and Apple in the Keychain (T9). |
| D-S3-11 | Testkit options: `--advertise host:port` publishes an address other than the bind (e.g. 10.0.2.2 for the emulator); `--sas <code>` or `--sas-stdin` lets the D role compare a typed SAS; `--port`. The node port is a node config value, default 11436, not a contract item. |
| D-S3-12 | Per-requester HMAC tie-break and lender admission threshold (S3_PLAN 4.2). |
| D-S3-13 | macOS S-M3 hardened launcher not built; stated limit. |
| D-S3-14 | Windows trust-raising verbs are in-process only. |
