# S2 on Android: one-click models in `:app` and `:wear`

Package `s2-android-wear`. The phone/tablet app and the standalone Wear OS app get a Models screen (filtered by fit), a consent
sheet, a resumable sha256-verified download with one fail-closed ledger row per HTTP hop, and a real local model that
answers through `llama.cpp`. Everything here is **EMULATOR EVIDENCE at best**; no row in this document is device validation.

## What runs where

| Piece | Phone / tablet (`:app`) | Wear OS (`:wear`) |
|---|---|---|
| Engine | `LlamaLocalEngine` in the app process, `EngineConfig(nCtx = 2048)` | `LlamaLocalEngine` in the app process, `EngineConfig(nThreads = 2, nCtx = 1024)` (equals `RamRule.classNCtx("watch")`) |
| How a model answers | Through the daemon: `127.0.0.1:11435`, `X-Asom-Policy: local-only` | **In process**: the Try screen calls the engine directly. No server, no port |
| Catalogue | v1 fixture merged with `StarterCatalogue` (`CatalogueMerge.withStarter`) | `StarterCatalogue` only (the watch needs no cloud routing catalogue) |
| Device profile | tablet if `smallestScreenWidthDp >= 600`, else phone; `ActivityManager` total RAM; `MemoryInfo.availMem` as the per-app limit; `StatFs`; os `android` | class `watch`, os `wearos`; same probes |
| Starter model | by `OneClickCatalogue` (phone and tablet: `qwen3-1.7b`) | `smollm2-360m-instruct-q8` |
| Downloads | `:storage` `DownloadWorker` (WorkManager: Wi-Fi only by default, storage not low) into `filesDir/models/{id}/` | same worker, same layout |
| Ledger | `:ledger` Room DB, `egress=download` row per hop, `callerPkg=asom` | same |
| Engine absent | `NoopEngine`, Status says `No local engine in this build`, `local-only` is `501 LOCAL_ENGINE_ABSENT` | same status text; Try is disabled and says why |

### Screens (phone / tablet)

Models: `OneClickCatalogue.list` with the starter marked; bytes, licence, publisher (`third-party build` for third-party quantisers),
fit result and reason. Consent sheet: bytes, licence, every host (`huggingface.co and its download CDN *.hf.co, e.g.
us.aws.cdn.hf.co`), checksum source (`verified by asom project` when `shaSource == hashed`, else `HF-reported`), Wi-Fi only (default on),
free storage, RAM numbers, Download / Cancel. Progress, cancel, resume (a kept `.part` file resumes with `Range`), evict, pin.
`Load & verify` runs `EngineConformance` and shows C1-C3 and C7 (plus C6 for an instruct model), the engine commit, the backend and,
when the build properties say emulator, the label `EMULATOR EVIDENCE`. The `Try` destination POSTs `stream: true` to
`127.0.0.1:11435` with the app's own device-owner token and shows the text, `X-Asom-Egress`, `X-Asom-Served-By` and the LOCAL badge.
Status shows `EngineInfo`, installed and loaded models. Ledger shows download rows (host, status) and local rows. About shows the
llama.cpp MIT line with the tag and commit read from `engine/llama.lock` at build time, and the model licences.

CI-only models (`stories260k`, `stories15m`, no licence) are listed **only** in a debug build run with the instrumentation argument
`asom.ci.allowCiOnly=true` (`CiGate`; unit-tested to be closed in release).

## The opt-in native engine

The native library is **opt-in at build time**, so the unedited S1 workflows (`ci.yml` APK job, `android-app.yml`) keep building without an NDK
or a network fetch and produce `NoopEngine` APKs.

```
./gradlew -Pasom.engine.native=true :app:assembleDebug :wear:assembleDebug      # or ASOM_ENGINE_NATIVE=1
```

- `settings.gradle.kts`, inside the existing Android-SDK block only (bare-JDK behaviour and `jvmTest` are unchanged): `:engine` (engine/, an
  inert parent) and `:engine:jni` (pure JVM, no NDK) are always included; `:engine:android` only with the property.
- `:app` and `:wear` depend on `:engine:jni` always and on `:engine:android` only when it is included
  (`if (findProject(":engine:android") != null)`).
- Both set `packaging { jniLibs { useLegacyPackaging = true } }` (extractNativeLibs). **D-S2-9:** without it the ggml DL CPU variants stay inside
  the APK and `ggml_backend_load_all_from_path` finds no CPU backend.
- Both set `NativeLoader.androidMode = true` and `NativeLoader.backendDir = applicationInfo.nativeLibraryDir` before the first load.
- Without the property there is no `.so`, `NativeLoader` fails with `EngineUnavailable`, and the app runs `NoopEngine`
  (`OneClickAppTest` covers the real constructor path and the status text).

## Downloads are fail-closed (invariant 3)

`DownloadWorker` delegates the transfer to `ModelDownloader` through `TransferRunner` (no `android.*`, JVM-tested).

- `DownloadLedgerSink` writes `DownloadHopEvent.toRouteRecord("asom")` to the ledger DB **synchronously, before the downloader reads a
  body byte, and rethrows any DB failure**. `ServiceLocator.installDownloadLedgerSink` marks `ledgerDegraded` and rethrows; there is no
  `runCatching`. The downloader turns the throw into `DownloadResult.LedgerUnavailable` with zero body bytes read.
- The worker refuses to start when the sink is absent (the process is not the asom app).
- A redirect is a hop: `huggingface.co` 302 then `*.hf.co` 200 is two rows. A starter id is accepted only on its compiled-in sha256.
- Room states: `QUEUED`, `DOWNLOADING`, `VERIFYING`, `VERIFIED`, `FAILED`, `CANCELLED`. `fileFor()` admits only `VERIFIED` (or the S1
  spelling `DOWNLOADED`). Offline import is `ModelDownloadManager.importLocalFile` (size and sha256 must match; no ledger row because no
  network event happened).
- A test hook (`failDownloadLedgerForTests`) makes the sink throw, **in debug builds only** (`BuildConfig.DEBUG`), to prove the above on an emulator.

### Wear: the network posture changed

S1 said the watch makes **no network attempt**. S2 (OD-S2-5) adds `android.permission.INTERNET` to `wear/AndroidManifest.xml`. The posture is now:
**no network attempt unless the owner taps Download** on the consent screen. Nothing runs in the background without that tap except
WorkManager resuming a queued download the owner started. No Data Layer, no Play services. S1 device row `DV-S1-wear-os.06` (airplane mode, no network
attempt) is still valid for a build with no download queued.

## Evidence per ABI and class

| Target | Level | What it proves | What it does not |
|---|---|---|---|
| arm64-v8a (phone, tablet, Wear) | **E1 only** | the native build and APK packaging (`libasom_engine.so` and the ggml variants present, 16 KB aligned, `extractNativeLibs`, no network symbols) | the ARM DL CPU variants are **never executed in CI** |
| armeabi-v7a (Wear) | **E1 only** | same, static baseline build | never executed in CI |
| x86_64 (emulators, debug builds only; release has no x86_64) | E3, **EMULATOR EVIDENCE** | one-click against Hugging Face with the product downloader, verified download, Load and verify, real inference through `127.0.0.1:11435`, tamper and ledger-failure refusal, offline answer | anything about ARM hardware, thermals, LMK, real Wi-Fi |
| Robolectric (`:wear`, `:app`) | E2 | screens, consent wording, in-process Try with a **fake engine** | inference |

## Device validation rows (all NEEDS-DEVICE-VALIDATION)

`docs/DEVICE_CHECKLIST_S2.md` rows DV-S2-android-phone.01-06, DV-S2-android-tablet.01-06 and DV-S2-wear-os.01-06 stay open. No emulator result closes
one. In particular: **watch fit is unvalidated against the Android low-memory killer.** `ModelFit` uses 600 permille of total RAM for the
`watch` class (an assumption, OD-S2-4); nobody has run a 360M model on a real watch under real memory pressure.

## CI: `.github/workflows/android-engine.yml`

| Job | Level | Notes |
|---|---|---|
| `build-unit` | E0, E1, E2 | `-Pasom.engine.native=true`: APKs of `:app` and `:wear` (debug, unsigned release), storage/app/wear unit and Robolectric tests, lint, APK policy (`--selftest` then real), per-ABI libs, 16 KB alignment, `extractNativeLibs`, release has no x86_64, no network symbols |
| `noop` | E0 | no property, no NDK: APKs contain no `libasom_engine.so`, `NoopEngine` test passes (the S1-compat proof) |
| `jvm-bare` | E0 | `./gradlew jvmTest` with `ANDROID_HOME` unset |
| `emulator-phone` (`pixel_7`, `pixel_tablet`, API 34 x86_64, KVM) | E3 | `OneClickE2ETest` with `asom.ci.allowCiOnly=true` |
| `emulator-wear` (API 34 `android-wear` x86_64) | E3 or BLOCKED | `OneClickWearE2ETest`; if the image does not boot the job is `BLOCKED(wear emulator)`, the Robolectric screen tests with a fake engine remain (E2, labelled), and the **S2 gate is NOT met for Wear** |

Emulator jobs read **CI not yet run** until a hosted run has been seen. The in-emulator download uses the PRODUCT downloader against Hugging Face.
`OneClickWearE2ETest` lists `stories15m` (not a watch model) under a phone-class fit, only in a debug build with `asom.ci.allowCiOnly=true`; the engine
runs with the watch configuration. That override is a test affordance and appears nowhere in a release build.

## Errata

- **ERR-AND-1.** `engine/tools/evidence.py` only accepts workflow `engine-native` and levels E0/E1/E4, and `engine/` is not an owned path of this package, so
  `android-engine.yml` writes its `asom.evidence/1` lines (step S2, levels E0/E1/E3) with `printf` in the style of `android-app.yml`.
- **ERR-AND-2.** The `Governor visible` row (DV-S2-android-phone.05) has no dedicated UI: the visible governor is the fit line on every model card and the engine's
  RAM guard (`MODEL_OOM`). A dedicated governor view is left to a later package.
- **ERR-AND-3.** `:app:assembleDebug` with the property fetches llama.cpp from GitHub through `tools/engine/fetch_llama.py` (commit and tree verified against
  `engine/llama.lock`) as part of `preBuild` of `:engine:android`; this is a build-time fetch, never an app behaviour.
- **ERR-AND-4.** `isolation-protected` paths (`app/`, `storage/`, `ledger/`, `settings.gradle.kts`, `gradle/`) change, so the integrator re-pin R3 is required; until then
  the isolation check (check 4) fails by design.
