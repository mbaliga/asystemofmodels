# S2 on Ubuntu Touch: one-click models with real local inference (package s2-ubuntu-touch)

Status: built and run on **linux x86_64 only**, in one container. Every arm64 step (the aarch64 runtime, the aarch64 native build, the
arm64 click) is **CI not yet run**. Nothing here is signed; every artifact is `-UNSIGNED-not-for-release`. No claim below is stronger than
its evidence label. **Nothing here is device evidence**: the OnePlus 6 on record runs Ubuntu Touch 20.04 and the click targets 24.04
(OD-3), so every device row is NEEDS-DEVICE-VALIDATION, and no 20.04 build exists. Ubuntu Touch is also outside the owner's validation fleet
(AD-11: macOS arm64, a Windows Surface Laptop, Android phones, headless Debian, Arch KDE): it is built and CI-tested, and its device rows have no
device to close them.

## What it is

The Ubuntu Touch node (the JVM child of the QML app, `ubuntu-touch/jvm/ut-host`) now holds the one-click catalogue, the fit filter, the
resumable verified downloader and a real `LlamaLocalEngine`. Inference is **in-process in the node** (OD-S2-1): no listener, no port, no
socket, no HTTP. The QML app talks to it over the private control pipe `asom-ut-ctl/1`, which is not the v1 HTTP contract and gains
frames only (additive; the v1 contract is untouched).

| Rule | How it holds |
|---|---|
| The app runs only while open | `work()` in `NodeSession` needs an active UI and a sound ledger, like a borrow; a download, a check or a generation is an open attempt, so the lifecycle FSM cancels it on freeze and the node never idle-closes under it. |
| The node does nothing on the network until the owner taps Download | `catalogue.list` and `engine.status` are answered from the compiled-in catalogue and the disk (UTC06 proves it with a transport that fails the test when called). `download.start` carries the **bytes and sha256 the consent screen showed**; the node refuses (`consent_mismatch`) unless they are the ones it would fetch, and refuses a model that is not in the list or does not fit, all before any network call. |
| Egress only for model downloads, each hop a FileLedger row before the body, fail-closed | The product `ModelDownloader` calls the node's `DownloadLedger`, which appends a `LabRouteRecord` (`egress download`, provider = host, model = file) to the node's `FileLedger` and **rethrows on write failure**. A throw aborts the transfer with zero body bytes read and puts the node in LEDGER_FAIL (FC-1). The catalogue.json fetch does not exist on this platform. |
| No BYOK keys, no telemetry | none added; `NativeLoader` and the engine make no network call (the engine's symbol check is `engine-native`'s). |
| Never `unconfined`; AppArmor policy groups unchanged | `asom.apparmor.in` is untouched; `check-groups.py` and the `unconfined` grep run in the click job. |
| Red/green never carry meaning | The starter mark is a bordered badge with words; LOCAL is a diamond plus "LOCAL" and "this device"; fit is words. `check_tokens.py` and `check_qml_text.py` pass. |
| NoopEngine when the library is absent | `EngineWiring.detect` (shared `desktop/node-core`): a real engine iff `NativeLoader` loaded the libraries from `-Dasom.engine.lib.dir` and every file matched `native-manifest.json`; else NoopEngine, and the UI says "No local engine in this build". |

The starter for `phone:ubuntu-touch` is `qwen3-0.6b` (compiled-in `fixtures/catalogue.starter.v1.json`; `UtDeviceProfile`: class `phone`,
os `ubuntu-touch`, arch from `os.arch`, `MemTotal` and `MemAvailable` from `/proc/meminfo`, free storage from `File.getUsableSpace`).
`nCtx` is `RamRule.classNCtx("phone")` = 2048; `EngineConfig.nThreads` is at most 4. `MemAvailable` is the `MemoryProbe` and also the per-app
limit in the fit (`availableAppBytes`). Models live in `~/.local/share/xyz.mdhv.asom.ut/models` (0700), under the confined data dir.

## The control frames (private pipe protocol; UTC06 pins them)

UI to node: `catalogue.list`, `download.start{modelId, bytes, sha256}`, `download.cancel{modelId}`, `engine.status`, `engine.verify{modelId}`,
`generate.start{rid, modelId, messages, params{maxTokens, temperaturePermille}}`, `generate.cancel{rid}`.
Node to UI: `catalogue{profile, models[]}`, `download.progress{modelId, bytes, total}`, `download.done{modelId, result, detail}`,
`engine.status{status}`, `engine.verified{modelId, ok, checks[], tokPerSecX10, reason}`, `generate.token{rid, delta}`,
`generate.end{rid, record, usage{promptTokens, completionTokens}, tokPerSecX10, finish}`; failures reuse `error{rid, code}` with the existing
`UiErrorCode` values (no new code). `download.done.result` is a closed set: `ok hash_mismatch size_mismatch host_refused http_error
insufficient_storage cancelled ledger_unavailable consent_mismatch unknown_model not_fit busy interrupted`. Integers only (tok/s is in tenths,
temperature in permille). A local generation's `record` is the projection of its terminal ledger row (`egress local`, `servedClass local`),
so its provenance line is "served by this device/<model>" from the same row as the ledger (Invariant 9).

`generate.cancel` by the owner stops generation with no `end` and no `error`, and writes a 499 row; the UI losing the foreground (or `shutdown`)
stops it and answers `error{INTERRUPTED_BY_SUSPEND}`, also with a 499 row. Downloads cancelled the same way keep the partial file.

## Screens

Models (list, starter mark, fit reason, size, licence, publisher, state, progress bar, Cancel, Resume, Check on this phone), the consent
screen (`ConsentDialog`: size in bytes, licence, publisher, hosts `huggingface.co` and the `*.hf.co` content network, checksum source
"hashed" or "hf-reported", free storage, the Wi-Fi note, "Nothing else leaves this phone"), Try (streamed tokens, LOCAL diamond and "this
device", tok/s), Status (engine line, and whether the plugin verified the libraries), Ledger (download and local rows named in words above the
row exactly as the node wrote it). The display is held (keep-display-on) while a download, a check or a generation runs.

## Packaging

`CMakeLists.txt` installs the staged libraries to `lib/<triplet>/asom-engine/` (`libasom_engine.so`, `libllama.so`, `libggml*.so`, the ggml CPU
variants, `native-manifest.json`) from `runtime/stage/engine`, which `tools/stage_engine.sh` fills from `engine/tools/build_native.sh` output after
`tools/check_engine_tree.py` checked every sha256, the aarch64 ELF machine, no unlisted `.so`, and **RUNPATH `$ORIGIN` on every library** (the
engine build sets it; this asserts it). The plugin (`NodeProcess::verifyEngineManifest`) checks the same list again before it spawns the node and
passes `-Dasom.engine.lib.dir=<click>/lib/<triplet>/asom-engine`; a changed, missing or unlisted library means the node starts **without** an engine
and Status says why. The node checks every file a third time inside `NativeLoader` and loads in `loadOrder`.
`runtime/jlink-modules.txt` is **unchanged**: `check_jar.py --limit-modules java.base,java.logging,jdk.crypto.ec,jdk.unsupported` ran the jar, the
native engine and a real HTTPS download under exactly that module set (the output is below).

## CI (`.github/workflows/ubuntu-touch-engine.yml`, CI not yet run)

| Job | Runner | What it does | Level |
|---|---|---|---|
| `jvm` | ubuntu-24.04 | `./gradlew -p ubuntu-touch/jvm utTest` including UTC06; law, token and text checks | E0 |
| `qml` | ubuntu-24.04, Clickable amd64 image | `clickable build`, native Qt tests, `tests/run_models_ci.sh` (qmltestrunner of `tst_Models.qml` under xvfb with six screenshots), `clickable test` | E2 |
| `runtime-jar` | ubuntu-24.04 | cross-jlinked aarch64 runtime and the node jar (as `ubuntu-touch-app.yml`), the `--limit-modules` proof | input of the next two |
| `node-aarch64` | ubuntu-24.04-arm (`uname -m` aarch64 and glibc <= 2.39 asserted) | `build_native.sh` with gcc-14, `check_engine_tree.py`, then `check_jar.py` on the jlink runtime with `--selftest-engine stories15m`: real download with the printed hop rows, verify, real generation with tok/s | E4, **VIRTUALIZED - NOT DEVICE EVIDENCE** |
| `click` | ubuntu-24.04-arm, Clickable arm64 image | arm64 click with the engine; unpack, assert presence, hashes, RUNPATH, aarch64; uploads `ubuntu-touch-click-arm64-s2-UNSIGNED-not-for-release` | E1 |

`--selftest-engine <modelId>` is CI only: it drives the real frames through a real `NodeSession` over in-process pipes, and it is the only
place a CI-only catalogue entry is offered (`allowCiOnly`); it is parsed in `Main.kt` and no frame can reach it. UTC06 includes a vector that
a CI-only model is neither listed nor downloadable through the frames.

## Device validation (DV-UT-S2), all NEEDS-DEVICE-VALIDATION

The nine rows are in `ubuntu-touch/docs/DEVICE_CHECKLIST_UT.md`: one-click of `qwen3-0.6b`; a ledger row before the transfer; a tampered file is
refused; airplane mode still answers with tok/s; the unfocused freeze stops generation cleanly; cancel and resume; the libraries under
confinement; memory and heat; non-fitting models are not downloadable. None is closed by any CI run (AD-10).

## Errata and open points

- **E-S2-UT-1 (the request goes out before the ledger row).** As in desktop's E-S2-DK-2: `ModelDownloader` sends each GET and writes the row when
  the headers arrive, before any body byte. The guarantee is "durable before the first body byte" (UTC06-007 checks the row count at the first
  body read against the number of requests made), not "before the request line". A ledger that cannot be written still leaves one request with its
  headers; that is core behaviour (`core/catalogue`), not changed here.
- **E-S2-UT-2 (the jar grew).** `kotlinx.coroutines` ships in `asom-ut-node.jar` now (the engine and the model services run on it); it was
  excluded before. The jar is 7.5 MB (it was about 4 MB). Everything else in the exclude list stays out.
- **E-S2-UT-3 (no `DesktopMemoryProbe`).** `EngineWiring`'s default probe uses `java.management`, which the jlinked runtime does not have, so the
  node passes its own `UtMemoryProbe` (`MemAvailable`; an unreadable `/proc/meminfo` answers 0, which makes the engine refuse every load).
- **E-S2-UT-4 (one-click only; no delete).** There is no "remove model" button: Cancel keeps the partial file, Resume continues it, a
  tampered file is refused by the check. Freeing storage means deleting `~/.local/share/xyz.mdhv.asom.ut/models/<id>`. Not in the brief; listed
  here so nobody assumes it.
- **E-S2-UT-5 (check cost, trust in `verified.json`).** `engine.verify` re-hashes the whole file each time; the engine itself trusts
  `verified.json` plus the file size, so a file changed after a check and before the next one is only caught by the next check (as
  desktop's E-S2-DK-4). A mismatch deletes `verified.json`, which stops the model being served.
- **E-S2-UT-6 (Wi-Fi is only words).** The node cannot tell a metered connection (DV-UT10 is open), so the consent screen can only say "use Wi-Fi".
- **E-S2-UT-7 (conformance scope).** `engine.verify` runs `EngineConformance` with default options: C1, C2, C3, C4a and C7 run; C4b, C5 and C6
  are SKIPPED (no long prompt, no second engine, not marked instruct). A pass on a hosted arm64 runner says nothing about a phone's speed.
- **E-S2-UT-8 (`check_qml_text.py` allow-list).** `Flickable` was added to `ALLOWED_TYPES` (a scrolling list; it renders no text). Every other
  check is unchanged. `tests/qml/tst_HylePages.qml` `test_modelsPage` no longer expects "One-click models arrive in step 2" (the page is the real one
  now: with no node behind it, it says "No node is connected to this page"); the three S1 screenshots `ubuntu-touch-app.yml` counts are still produced.
- **E-S2-UT-9 (new fake node frames).** `tests/fake_node.py` and `FakeNode.kt` (`--fake-ui`) gained the model frames; `check_fake_nodes.py`
  compares 48 frames and they are identical.
- **E-S2-UT-10 (UTC06 and the index).** `conformance/utc/UTC06-models.json` (40 vectors, all `oracle: self`) is new, `INDEX.json` lists it,
  `VERSION` stays 0.1.0 (no existing vector file changed), `UtcIndexTest` now expects six families.
- **E-S2-UT-11 (not run here).** The JDK 17 leg of `ubuntu-touch.yml` (only JDK 21 is installed here; every module compiles to bytecode 17), the
  Clickable images, `click-review`, the arm64 steps, the real Lomiri.Components (the QML tests ran against the stand-in in `tests/qml/lomiri-stub`,
  under xvfb), and `ASOM_UT_REQUIRE_ENGINE` reaching CMake through Clickable's container (the click job's tree check enforces the engine either way).
- **E-S2-UT-12 (generation failure rows).** A generation that fails before the first token (`MODEL_OOM`, `CONTEXT_OVERFLOW`, an engine error)
  writes a terminal local row with the HTTP status and no served class; its error frame follows the row.

## Run in the container (linux x86_64, JDK 21; label: LAB, NOT UT, NOT DEVICE EVIDENCE)

- `engine/tools/build_native.sh`: `engine/build/native/linux-x86_64`, 18 libraries, lock commit `dd53f70d089f8b57db9d9e4f44f3201a16668637` (E1).
- `./gradlew -p ubuntu-touch/jvm utTest`: 73 tests, 0 failed (was 64): `Utc06ModelsTest` (the 40 vectors, 19 laws each exercised at least once,
  plus the read-only-frames test) and `ModelsUnitTest` (7). UTC06 laws printed by the run: cancel-download 3, cancel-generation 1, ci-only-gate 1,
  closed-set-reject 10, closed-set-roundtrip 3, consent-no-network 6, download-ok 3, freeze-or-shutdown-writes-row 2, generate-row 1,
  ledger-before-body 1, ledger-fail-aborts-before-body 2, ledger-fail-stops-node 3, local-provenance 1, part-kept 2, refusals 3, resume-range 1,
  single-download 1, tamper-refused 1, verify 3.
- `check_jar.py java asom-ut-node.jar --limit-modules java.base,java.logging,jdk.crypto.ec,jdk.unsupported --engine-lib-dir engine/build/native/linux-x86_64
  --engine-model stories15m` (this is the x86_64 equivalent of the CI `--selftest-engine` step, LAB x86_64, not UT): selftest, `--profile=ut` session,
  `check_fake_nodes` (48 identical frames) and the engine self-test all passed. The engine part printed, abridged:

```
engine.status: {"present":true,"backend":"CPU","commit":"dd53f70d089f8b57db9d9e4f44f3201a16668637","reason":"","nCtx":2048,"installed":[]}
catalogue.list: profile {"class":"phone","os":"ubuntu-touch","arch":"x86_64",...}; 12 models offered
model: 19077344 bytes, sha256 66967fbece6dbe97..., hashed, fit true
download.done: ok (verified 19077344 bytes, sha256 matches)
ledger row: egress=download provider=huggingface.co file=stories15M-q4_0.gguf status=302 latencyMs=611
ledger row: egress=download provider=us.aws.cdn.hf.co file=stories15M-q4_0.gguf status=200 latencyMs=359
engine.verify C1: PASS / C2: PASS / C3: PASS / C4a: PASS cancelled in 23 ms; next request ok / C7: PASS ttftMs=4 tokPerSec=81.4
generate.end: 48 tokens, 115.3 tok/s, finish length
selftest-engine: OK
```

- The plugin's native Qt tests (`tests/native/tst_plugin.cpp`, a local Qt 5.15.13 build): 18 results, 0 failed, including the engine manifest check
  (changed, missing, unlisted, symbolic-link, bad-manifest and path-traversal cases) and the property passing.
- QML under xvfb with the Lomiri stand-in: 69 tests, 0 failed, including `tst_Models.qml` (10) and the six `ut-page-S2-*.png` grabs; the S1 token,
  text and tree checks pass (`check_tokens.py`, `check_texts.py`, `check_qml_text.py`).
- `ubuntu-touch/tools/isolation.sh`: all checks passed (check 4 against `UT_BASE_SHA` 8ef4366, OK; no re-pin was needed for it).
- `cmake --install` of the plugin with a staged engine and `check_click_tree.py --require-engine`: OK with the engine from the x86_64 build, and the
  same tree FAILS with `--arch arm64` (the x86_64 libraries are refused as "expected AArch64"), which is the negative control of the arm64 assertion.
