# S2 desktop: one-click models with real local inference (package s2-desktop)

Status: built and run on **linux x86_64 only**, in one container. Every other OS and architecture is **CI not yet run**.
Nothing here is signed; every artifact is `-UNSIGNED-not-for-release`. No claim below is stronger than its evidence label.

## What it is

The Compose for Desktop app (`desktop/app-ui`) runs real llama.cpp inference **in-process** with `desktop/node-core` (OD-S2-1:
no socket, no listener; the `127.0.0.1:11435` path on desktop OSes is proven by `engine-native`, package s2-engine-jvm).

| Screen | What it does |
|---|---|
| Models | `OneClickCatalogue.list` filtered by fit on this device (the starter is marked; models that do not fit appear only on request, with the reason). CI-only models (stories15m) appear only with `-Dasom.ci.allowCiOnly=true`. |
| Consent | Before any byte moves: size in bytes, licence, publisher, pinned revision, sha256 and its source (`shaSource`: "hashed" or "hf-reported"), every host (`huggingface.co`, and `*.hf.co` as the CDN it redirects to), free storage against the need, and the fit numbers (RAM need at nCtx 2048 against the 750 permille limit). Decline changes nothing. |
| Download | The product `ModelDownloader`: resumable (Range), sha256-verified, fail-closed. One `egress=download` row **per HTTP request or redirect hop** in the node's JSONL ledger, durable (written and forced) before the first body byte; `LedgerUnavailableException` aborts the transfer before the body. Progress, Cancel (the partial file is kept), Resume, Evict. A tampered or damaged file is refused and deleted. |
| Load & verify | Re-hashes `weights.gguf` against the pinned sha256 (a mismatch is refused, `verified.json` is removed so the engine stops serving it), then runs `EngineConformance` on this device: C1-C3 must pass and nothing may fail. Shows llama.cpp commit, backend and tok/s. |
| Try | Streams tokens from the in-process `LlamaLocalEngine`, with the LOCAL badge (violet circle plus the words "this device"). One local ledger row per run (`RouteRecord`, egress LOCAL, servedProvider `local`, written by the app). |
| Status | Device class, OS, arch, RAM, free storage, data directory, and the engine line: `llama.cpp <commit> <backend>` or "No local engine in this build". |
| Ledger | The JSONL rows (download and local), newest first. |
| About | llama.cpp MIT notice, the licence of each catalogue model, the Hyle font licence. |

`desktop/node-core` now wires a real engine **iff** `NativeLoader` loaded the library (`EngineWiring.detect`), else `NoopEngine`.
Self-test line: `[ok] engine: NoopEngine ...` without the library, `[ok] engine: llama.cpp <commit> <backend>` with it. Models live in
`<node data dir>/models`; `EngineConfig.nCtx` is 2048 (`RamRule.classNCtx("desktop")`); `DesktopMemoryProbe` reads
`com.sun.management.OperatingSystemMXBean` (Linux uses `MemAvailable`; macOS uses half of RAM as a floor because the JDK excludes the file cache).
`DesktopDeviceProfile`: `os` from `os.name`, `arch` from `os.arch` (x86_64 or aarch64); class `handheld` when the Linux DMI
product is Jupiter or Galileo (Steam Deck), `laptop` when a battery exists (Linux `/sys/class/power_supply/BAT*`, macOS `pmset -g batt`,
Windows `Win32_Battery` through PowerShell), else `desktop`.

The app's data directory is `-Dasom.data.dir`, else `ASOM_DATA_DIR`, else `$XDG_DATA_HOME` or `~/.local/share` (Linux),
`~/Library/Application Support` (macOS), `%LOCALAPPDATA%` (Windows), plus `asom-ui`. The app has no HostMode (the platform modules are
not on its classpath), so it keeps its own ledger file `<data dir>/ledger/ledger.jsonl`.

## Build

```
engine/tools/build_native.sh            # or engine/tools/build_native.ps1 on Windows; run BEFORE Gradle
./gradlew -p desktop :app-ui:test :node-core:test           # xvfb-run on Linux
./gradlew -p desktop :app-ui:oneClickE2E                    # REAL download from Hugging Face and real inference; xvfb-run on Linux
./gradlew -p desktop :app-ui:installDist
build/install/asom-ui/bin/asom-ui --render-screens <dir> --s2    # models, consent, try, ledger, status PNGs
build/install/asom-ui/bin/asom-ui --engine-status                # "engine: llama.cpp <commit> <backend>" or "engine: none (No local engine in this build)"
```

`:app-ui:bundleEngineNative` copies `engine/build/native/<os>-<arch>/` into the app resources
`xyz/mdhv/asom/engine/native/<os>-<arch>/` (every library and `native-manifest.json`, which carries the `loadOrder`). A missing directory, or
`-Pasom.engine.bundle=false`, is a **NoopEngine build**: both builds are tested (`NoopEngineBuildTest`, and the `ut-and-noop` CI job).
At run time `NativeLoader` extracts the resources to a per-user cache (verified by sha256 against the manifest), then loads in `loadOrder`.

## Evidence

Labels: E0 unit tests, E1 unsigned native build, E2 headless screenshots, E4 real download and real in-process inference on a
runner CPU. **Every E4 and E2 line from a hosted runner is "VIRTUALIZED - NOT DEVICE EVIDENCE"**: a hosted runner is a VM.

| OS / arch | Runner | Built and run here (container) | Hosted CI (`desktop-engine.yml`) |
|---|---|---|---|
| Linux x86_64 | ubuntu-24.04 | E1, E0, E4 and E2 run in the container (section "Run in the container" below) | CI not yet run |
| Linux aarch64 | ubuntu-24.04-arm | not run (needs gcc 14, as engine-native) | CI not yet run |
| Windows x64 | windows-2025 | not run (no Windows) | CI not yet run |
| Windows arm64 | windows-11-arm | not run (no Windows) | CI not yet run. A **single clang-cl baseline build without DL variants** (engine ERRATA); the E4 line proves that baseline only, not any CPU-specific speed |
| macOS arm64 | macos-26 | not run (no macOS) | CI not yet run. Metal is built but `n_gpu_layers = 0`, so CPU inference |
| macOS x86_64 | macos-15-intel (primary), macos-26-intel (informational, gates nothing) | not run | CI not yet run |

Evidence lines are appended to `evidence.jsonl` (`asom.evidence/1`, step `S2`, workflow `desktop-engine`) per level and uploaded with the artifacts
`desktop-engine-<os>-<arch>-UNSIGNED-not-for-release`.

### Intel macOS coverage and its horizon

Intel Macs are covered by `macos-15-intel` (the primary Intel label; `uname -m` is asserted `x86_64` first; Rosetta is never Intel evidence). The
engine is built CPU-only (Metal off) with the AVX2 baseline made explicit, and the AVX2 report is asserted by engine-native. GitHub has said x64 macOS
images end; **plan for the Intel lane to disappear around 2027** (medium confidence on the date). When it does, Intel Mac coverage ends
with it and the Intel Mac row stays NEEDS-DEVICE-VALIDATION with no owner hardware (AD-11). `macos-26-intel` exists but whether it bills as a standard
runner is unconfirmed, so it is informational only.

### Owner fleet (AD-11, AD-13)

The owner's classes come first: macOS arm64, a Windows Surface Laptop (arch read on the device; both Windows builds ship), Android phones (another
package), a headless Debian host (node and CLI only; this app is not for it), two Arch KDE desktops (this app on Linux x86_64). Intel Mac and the Steam Deck have no owner hardware: NDV.

## Device validation (DV-S2), all NEEDS-DEVICE-VALIDATION

None of these is closed by any CI run. Only an owner run on the real device closes a row (AD-10).

| Row | Device | Checks | Status |
|---|---|---|---|
| DV-S2-D1 | macOS arm64 (owner) | one-click of the class starter (`qwen3-8b` on a laptop/desktop with Apple silicon, if the RAM fits) shows the consent panel, a ledger row before the transfer, VERIFIED; Load & verify passes C1-C3 and shows tok/s; Try streams; a tampered file is refused; airplane mode still answers | NEEDS-DEVICE-VALIDATION |
| DV-S2-D2 | Windows x64 or arm64 (Surface Laptop; read the arch on the device) | the same; the SmartScreen first-run warning for an unsigned app is expected (AD-12); arm64 runs the single clang-cl baseline | NEEDS-DEVICE-VALIDATION |
| DV-S2-D3 | Linux x86_64, Arch KDE (two desktops) | the same; class is `desktop` unless a battery is present (`laptop`) | NEEDS-DEVICE-VALIDATION |
| DV-S2-D4 | Linux aarch64 | the same | NEEDS-DEVICE-VALIDATION (no owner device) |
| DV-S2-D5 | Intel Mac (macOS x86_64) | the same with the Intel starter `qwen3-1.7b` (`laptop:macos-x86_64`); AVX2 CPU backend reported | NEEDS-DEVICE-VALIDATION (no owner hardware; hosted Intel lane ends ~2027) |
| DV-S2-D6 | Steam Deck (x86_64, handheld) | class shows `handheld` (DMI Jupiter or Galileo); starter `qwen3-4b`; the Deck's shared RAM and the governor under a game | NEEDS-DEVICE-VALIDATION (no owner hardware) |
| DV-S2-D7 | all of the above | the 4 starters over 1 GiB (qwen3-1.7b, 4b, 8b, 14b) are `hf-reported` until hashed (`catalogue-live` hash-large dispatch run or the owner); the consent panel says "hf-reported" until then, and their rows cannot close | NEEDS-DEVICE-VALIDATION |

## Errata and open points

- **E-S2-DK-1 (the CDN host).** The consent panel lists the catalogue's `hosts` (`huggingface.co`, `*.hf.co`). The run here saw `huggingface.co` answer 302 and
  `us.aws.cdn.hf.co` answer 200 (matches `*.hf.co`). CDN host drift is an accepted risk (S2 plan section 8).
- **E-S2-DK-2 (the downloader sends the request before the ledger row).** `ModelDownloader` issues each GET, and writes the row as soon as the headers arrive and before any
  body byte. The row is therefore after the request line and headers, not before them. The guarantee is "durable before the first body byte", which the E2E proves with a transport
  that checks the ledger file at the first body read. A ledger that cannot be written still leaves one header-only request; that is core behaviour (`core/catalogue`), not changed here.
- **E-S2-DK-3 (ledger row for a refused hop).** A connect failure is ledgered with status 0.
- **E-S2-DK-4 (Load & verify cost).** It re-hashes the whole file every time (a 9 GB model takes about a minute), so a tampered file cannot be loaded on the strength of a stale `verified.json`. The engine itself still trusts `verified.json` plus the file size, so a file changed after Load & verify and before the next one is only caught by the next Load & verify.
- **E-S2-DK-5 (memory probe).** `DesktopMemoryProbe` on macOS uses half of physical RAM as a floor (a heuristic; the JDK excludes the file cache). NDV on a Mac.
- **E-S2-DK-6 (Windows battery probe).** `Win32_Battery` through `powershell.exe`, not a native probe; untested on Windows; a failure reads as "no battery" (class `desktop`).
- **E-S2-DK-7 (no HostMode).** The app does not use `HostFinder`, so it has no `NodePaths`; it keeps its own `AppDirs`. `asom-node` (the CLI node) wires the same engine under `platform.paths(mode).dataDir/models`.
- **E-S2-DK-8 (shared node-core and Ubuntu Touch).** `:node-core` gained `api(project(":engine:jni"))`. The one changed output line is the self-test engine line (`[ok] engine: NoopEngine (...)` is unchanged without the library; `[ok] engine: llama.cpp <commit> <backend>` with it). `asom-node` status JSON is unchanged (`engine.backend`, `engine.hasLocalEngine`). For s2-ubuntu-touch: nothing else changed; `./gradlew -p ubuntu-touch/jvm utTest` is run by the `ut-and-noop` job and was run here.
- **E-S2-DK-9 (S1 workflow).** `desktop-app.yml` still counts exactly six PNGs from `--render-screens <dir>`; the S2 screens are rendered with `--render-screens <dir> --s2` (five PNGs) and by the E2E.
- **E-S2-DK-10 (no listener).** `grep -rE "ServerSocket|embeddedServer|AsomServer\(|HttpServer"` over the diff finds none; `SourceHygieneTest` and `NoNetworkTest` stay green.
- **E-S2-DK-11 (conformance scope).** Load & verify runs C1-C3, C4a and C7 (C4b needs a 1500-token prompt, C5 a second engine, C6 an instruct model; they are SKIPPED, shown as such). A pass on one runner says nothing about speed on another device.
- **E-S2-DK-12 (integrator action: `desktop/tools/check_law.py`).** `:node-core` now depends on `:engine:jni` (required: `EngineWiring` builds the real engine). The desktop
  dependency table `ALLOWED_DEPS["node-core"]` in `desktop/tools/check_law.py` (integrator-owned, not edited here) does not list `:engine:jni`, so
  `python3 desktop/tools/check_law.py` prints `VIOLATION: node-core: depends on [':engine:jni'], which the desktop dependency law does not allow`. `:engine:jni` is already in its `MAPPED`
  set. One-line fix for the integrator: add `":engine:jni"` to the `node-core` set. `desktop-macos.yml` and `desktop-windows.yml` run that script, so they stay red until it is fixed. Nothing else in `check_law.py` fired.
- **E-S2-DK-13 (check_workflows.py with one file).** `check_workflows.py .github/workflows/desktop-engine.yml` passes every rule on the new file (10 pinned third-party uses, 25 bodies, 2 checkouts with `persist-credentials: false`, top-level `permissions`) and then reports the `images` rule as vacuous, because this workflow names no container image. That is the script's non-vacuity rule for a single-file run, not a defect of the file.

## Run in the container (linux x86_64, JDK 21, 4 cores; label: LAB, NOT DEVICE EVIDENCE)

All of this ran on one Linux container (kernel 6.18, 15 GiB RAM); `xvfb-run` supplied the display. Real network through the sandbox proxy.

- `engine/tools/build_native.sh`: built `engine/build/native/linux-x86_64` (18 libraries, DL CPU variants, `native-manifest.json`, lock commit `dd53f70d089f8b57db9d9e4f44f3201a16668637`); the no-network symbol check passed on every library (E1).
- `./gradlew -p desktop :node-core:test`: green (includes the new `EngineWiringTest`, `DesktopMemoryProbeTest`, `DesktopDeviceProfileTest`, `LedgerBridgeTest` and the self-test case with a wired engine) (E0).
- `xvfb-run ./gradlew -p desktop :app-ui:test`: 24 tests green: `AppUiTest` 5, `ModelsScreenTest` 7, `NoopEngineBuildTest` 3, `HyleLiteralGuardTest` 5, `FontVendorTest` 3, `NoNetworkTest` 1 (E0).
- `xvfb-run ./gradlew -p desktop :app-ui:oneClickE2E` (real Hugging Face download of stories15m, real in-process inference), 5 tests green. Excerpt of the output:

```
E2E engine: llama.cpp dd53f70d089f8b57db9d9e4f44f3201a16668637 CPU
E2E ledger rows (after download): 2
  {"ts":1796841098662,"callerPkg":"desktop","requestedModel":"stories15m","servedProvider":"huggingface.co","servedModel":"stories15M-q4_0.gguf","egress":"DOWNLOAD","bytesOut":0,...,"latencyMs":762,"status":302}
  {"ts":1796841099043,"callerPkg":"desktop","requestedModel":"stories15m","servedProvider":"us.aws.cdn.hf.co","servedModel":"stories15M-q4_0.gguf","egress":"DOWNLOAD","bytesOut":0,...,"latencyMs":365,"status":200}
E2E durable-before-body: 1 body read(s), 0 violations; requests=[huggingface.co 302, us.aws.cdn.hf.co 200]
E2E Load&verify: ok=true backend=CPU commit=dd53f70d089f8b57db9d9e4f44f3201a16668637 tokPerSec=340.4
  C1 PASS, C2 PASS, C3 PASS, C4a PASS (cancelled in 38 ms), C4b/C5/C6 SKIPPED, C7 PASS (ttftMs=48 tokPerSec=340.4 tokens=32)
E2E Try summary: 96 tokens in 1335 ms at 76.3 tok/s (in-process, no network)
  {"...","servedProvider":"local","servedModel":"stories15m","egress":"LOCAL","bytesOut":0,"tokensIn":11,"tokensOut":96,"latencyMs":1335,"status":200}
E2E tamper: Refused: the file on disk does not match the pinned sha256 (tampered or damaged). It will not be loaded.
E2E tamper (part): Refused: sha256 mismatch (expected 66967fbece6d..., got 494a49de54c9...). The file was deleted.
E2E ledger failure: LedgerUnavailable(...); body reads=0; state=Failed(message=LedgerUnavailable: ...)
E2E cancel: partial=4205039 of 19077344
E2E resume: [huggingface.co 302 range=bytes=4205039-, us.aws.cdn.hf.co 206 range=bytes=4205039-]
E2E cache-hit: imported from cache, 0 network calls, 0 ledger rows
```

  The two tok/s numbers differ because C7 measures a 32-token greedy run and Try a 96-token sampled run, both on a VM; neither says anything about another device.
  The five PNGs (models, consent, try, ledger, status) were written by the test and by `asom-ui --render-screens <dir> --s2` (E2).
- NoopEngine build (`-Pasom.engine.bundle=false`): `:app-ui:test`, `:app-ui:installDist` and `:app-ui:oneClickE2E` green; the jars contain no `xyz/mdhv/asom/engine/native/` entry; `asom-ui --engine-status` prints
  `engine: none (No local engine in this build): no native engine for linux-x86_64 in this build`.
- `./gradlew -p ubuntu-touch/jvm utTest`: BUILD SUCCESSFUL (node-core shared with Ubuntu Touch).
- The S1 `desktop-app.yml` commands: `:app-ui:test`, `:app-ui:installDist`, `asom-ui --render-screens build/screens` wrote exactly 6 PNGs; `check_no_kmp.py` OK.
- `./gradlew -p desktop desktopTest` (node-core and node) BUILD SUCCESSFUL; `./gradlew jvmTest` at the root BUILD SUCCESSFUL, but with every test task FROM-CACHE (no root input changed), so it adds no new evidence beyond "unchanged".
- Not run: any other OS or architecture, Windows or macOS paths (battery probes, `pmset`, PowerShell), the clang-cl build, and every device row.
