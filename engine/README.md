# engine: the llama.cpp engine for every JVM host

Package `s2-engine-jvm` of S2 (one-click models and the on-device engine). One native library, `asom_engine` (a C shim plus a
JNI binding over the pinned llama.cpp), one pure-JVM Kotlin binding, and the Android AAR that carries the native build.

| Piece | Path | What it is |
|---|---|---|
| llama.cpp pin | `llama.lock` (s2-foundation's) | tag `b12650`, commit `dd53f70d...`, tree `5fedd2f8...`. **Never committed**: fetched by `tools/engine/fetch_llama.py`. |
| C shim | `native/asom_engine.h`, `native/asom_engine.c` | load, model info, chat template, tokenize, generate (token callback), cancel, stats, backend info, NLL. Makes **no network call**. |
| JNI | `jni/asom_jni.c` | binds `xyz.mdhv.asom.engine.LlamaNative`; throws only `EngineLoadException` / `EngineNativeException`. |
| CMake | `native/CMakeLists.txt` | takes `LLAMA_SRC_DIR`, adds llama.cpp with every mandatory no-network option, builds `asom_engine`. |
| Kotlin binding | `jni/` (Gradle `:engine:jni`, `kotlin("jvm")`, bytecode 17, no `android.*`) | `NativeLoader`, `LlamaRuntime`, `LlamaLocalEngine`. |
| Conformance | `conformance/` (Gradle `:engine:conformance`, `engineTest`) | `EngineConformance` against the real engine, prefill-cancel proof, NLL, real `AsomServer` E2E. |
| Android | `android/` (Gradle `:engine:android`, only with an Android SDK) | AAR: native build for `arm64-v8a`, `armeabi-v7a` (+ `x86_64` debug). No Kotlin code. |
| Tools | `tools/` | `build_native.sh`, `build_native.ps1`, `make_manifest.py`, `check_native_layout.py`, `fetch_ci_model.py`, `check_inert_build_script.py`, `check_android_aar.py`, `evidence.py`. |

CI: `.github/workflows/engine-native.yml`. Spec rows that differ from the plan: [`ERRATA.md`](ERRATA.md).

## Evidence levels (what runs where)

| Level | Where | Meaning |
|---|---|---|
| E0 | every desktop runner, `./gradlew -p engine :engine:jni:test` | JVM unit tests with a fake runtime: loader decisions incl. `loadOrder`, RAM guard, template selection, queue fairness, `max_tokens` defaulting. No native library needed. |
| E1 | every desktop runner + `android-abis` | native build from the pinned tree, no-network symbol check, library-resolution checks. Android ABIs are **E1 only**. |
| E4 | every desktop runner | real `stories260k` / `stories15m` inference (and `SmolLM2-360M-Instruct` C6 on ubuntu-24.04 and macos-26) on the runner CPU, incl. the real `AsomServer`. Labelled **VIRTUALIZED - NOT DEVICE EVIDENCE**. |
| D | owner devices | the only level that closes a device row. ARM DL variants are never executed in CI, so every Android and Windows-ARM device row stays `NEEDS-DEVICE-VALIDATION`. |

Status of this package: see the commit message and the report that came with it. Anything not listed there as run, did not run.
Windows and macOS jobs read **CI not yet run** until a hosted run has been seen.

## Per-target build options

Every profile also passes the no-network floor of `tools/engine/README.md`
(`LLAMA_BUILD_COMMON/TESTS/TOOLS/EXAMPLES/SERVER/APP/UI=OFF`, `LLAMA_USE_PREBUILT_UI=OFF`, `LLAMA_CONNECT=OFF`, `LLAMA_OPENSSL=OFF`,
`LLAMA_TOOLS_INSTALL=OFF`), plus `GGML_NATIVE=OFF` and `GGML_OPENMP=OFF`. Each build writes its exact options into
`native-manifest.json` (`cmakeOptions`).

| Target | Profile | Options | Compiler |
|---|---|---|---|
| linux x86_64, linux aarch64 | `dl` | `BUILD_SHARED_LIBS=ON`, `GGML_BACKEND_DL=ON`, `GGML_CPU_ALL_VARIANTS=ON` | system GCC (CI: ubuntu-24.04 GCC 13) |
| windows x64 | `dl` | same as above | MSVC (Visual Studio 17 2022 generator) |
| windows arm64 | `windows-arm64` | `BUILD_SHARED_LIBS=ON`, **no DL, no ALL_VARIANTS**, `GGML_CPU_ARM_ARCH=armv8.2-a+dotprod` | **clang-cl only** (ERR-ENG-1) |
| macOS arm64 | `macos-arm64-metal` | shared, no DL, `GGML_METAL=ON`, `GGML_METAL_EMBED_LIBRARY=ON`; CI runs with `n_gpu_layers=0`, Metal is informational | AppleClang, deployment target 13.3 |
| macOS x86_64 | `macos-x86_64-avx2` | shared, no DL, `GGML_METAL=OFF`, `GGML_SSE42/AVX/AVX2/BMI2/FMA/F16C=ON`; the runtime test asserts `AVX2=1` in `asom_backend_info` | AppleClang, deployment target 13.3 |
| Android arm64-v8a, x86_64 | `dl` (auto) | `dl` options + `ANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON`, `-Wl,-z,max-page-size=16384` on every library | NDK r27d (`27.3.13750724`) |
| Android armeabi-v7a | `static` (auto) | static baseline, no DL, `GGML_LLAMAFILE=OFF` (ERR-ENG-4) | NDK r27d |
| fallbacks | `static-x86-64-v2`, `static-armv8` | exist for a target where DL cannot be made green; **none is in use**; using one needs an ERRATA row | |

Library resolution (checked by CI, not assumed):

- Linux: `CMAKE_BUILD_WITH_INSTALL_RPATH=ON`, `INSTALL_RPATH='$ORIGIN'`; CI asserts `readelf -d` RUNPATH contains `$ORIGIN` on every library.
- macOS: `CMAKE_MACOSX_RPATH=ON`, `INSTALL_NAME_DIR='@rpath'`, `INSTALL_RPATH='@loader_path'`; CI asserts `otool -l` LC_RPATH and `otool -D` install names `@rpath/...`.
- Windows: `native-manifest.json` carries `loadOrder` (`ggml-base`, `ggml`, `llama`, `asom_engine`; non-DL adds `ggml-cpu`); `NativeLoader` `System.load`s each DLL by full path in that order, because the JDK's `LoadLibrary` does not search the loading DLL's directory. Variant DLLs are loaded by full path from `asom_load_backends` and resolve `ggml-base` by its already-loaded module name. CI checks `dumpbin /dependents` against `loadOrder`.

## Building the native library: `build_native`

```
engine/tools/build_native.sh   [--profile P] [--build-type Release] [--jobs N] [--src DIR] [--skip-fetch] [--cmake-arg ARG]...   # Linux, macOS
engine\tools\build_native.ps1  [-Profile P] [-BuildType Release] [-Jobs N] [-Src DIR] [-SkipFetch] [-CMakeArg ARG[]]               # Windows
```

Both: fetch llama.cpp by `llama.lock` (commit **and** tree verified) into `engine/build/llama-src`, configure `engine/native`,
build, run `tools/engine/check_no_network_symbols.py` on **every** produced library (the build fails on a network import),
stage `engine/build/native/<os>-<arch>/` (`os` = `linux|windows|macos`, `arch` = `x86_64|aarch64`) with every `.so`/`.dylib`/`.dll`
and `native-manifest.json`, run `check_native_layout.py`, and print `STAGE=<dir>` as the last line. Other packages call these
two scripts unchanged. A cold build takes about 3.5 minutes on 4 cores (Linux x86_64, 14 CPU variants).

`native-manifest.json` (`asom.engine-native/1`): `lockCommit`, `lockTree`, `os`, `arch`, `profile`, `files:[{name, sha256}]`,
`loadOrder`, `backendDl`, `cmakeOptions`, `compiler`.

## Using the engine

### Mapping `:engine` and `:engine:jni` into a build

`engine/` is a build of its own (`engine/settings.gradle.kts`, `./gradlew -p engine ...`). Another build (the desktop build, the
Ubuntu Touch JVM build, a later app build) uses it by **directory mapping**, never `includeBuild`:

```kotlin
include(":engine")
project(":engine").projectDir = file("../engine")          // relative to that settings file
include(":engine:jni")
project(":engine:jni").projectDir = file("../engine/jni")
```

`:engine` is engine/ as a parent project, so **`engine/build.gradle.kts` must stay inert** (comments only; CI runs
`engine/tools/check_inert_build_script.py`). `:engine:jni` depends on `project(":core:inference-api")` and `project(":core:catalogue")` under
their **root** paths, so the consuming build must map those too. `desktop/settings.gradle.kts` and `ubuntu-touch/jvm/settings.gradle.kts` already do.

### Loading and fallback

```kotlin
val engine: LocalEngine = try {
    LlamaLocalEngine(ModelLayout(modelsDir), { catalogue }, memoryProbe, EngineConfig(nThreads = 4))   // loads the native library
} catch (e: EngineUnavailable) {
    NoopEngine          // the UI says "No local engine in this build"
}
```

`NativeLoader` decides in this order: Android mode (`java.vendor` contains `Android`, or `NativeLoader.androidMode = true`:
`System.loadLibrary("asom_engine")`, then backends from `NativeLoader.backendDir`, which the app sets to
`applicationInfo.nativeLibraryDir`); else `-Dasom.engine.lib.dir=<stage dir>` (every file checked against the manifest sha256, loaded in
`loadOrder`); else the classpath resources `xyz/mdhv/asom/engine/native/<os>-<arch>/` extracted to a per-user cache keyed by the manifest
(`asom.engine.cache.dir` overrides it). After loading, `asom_backend_info` must list a CPU backend, else `EngineUnavailable("no CPU backend")`.
Packaging the staged directory as those classpath resources is the job of the consuming app's build.

### The Android packaging requirement

**Consuming apps MUST set `packaging { jniLibs { useLegacyPackaging = true } }`.** Without it the ggml DL CPU-variant `.so` files are not
extracted to `nativeLibraryDir`, `ggml_backend_load_all_from_path` finds no CPU backend and the engine is unusable (D-S2-9).
The AAR itself contains no Kotlin code, no GMS, no `INTERNET` permission; `MemoryProbe` and `nativeLibraryDir` glue live in the app.

## Running the tests

```
export ANDROID_HOME=                                    # pure JVM
./gradlew -p engine :engine:jni:test                    # E0, no native library
engine/tools/build_native.sh                            # E1
python3 -I engine/tools/fetch_ci_model.py --id stories260k --cache-dir engine/build/ci-models   # CI plumbing, sha256 verified
python3 -I engine/tools/fetch_ci_model.py --id stories15m  --cache-dir engine/build/ci-models
./gradlew -p engine engineTest -Pasom.engine.lib.dir=$PWD/engine/build/native/linux-x86_64 -Pasom.ci.models.dir=$PWD/engine/build/ci-models
#   add -Pasom.ci.instruct=true (needs smollm2-360m-instruct-q8) for C6
#   add -Pasom.e2e.port=11435 to run ONLY the explicit 127.0.0.1:11435 proof
export ANDROID_HOME=/opt/android-sdk; ./gradlew -p engine :engine:android:assembleRelease :engine:android:assembleDebug   # E1, needs ndk;27.3.13750724 and cmake;3.22.1
```

`engineTest` is enabled only with `-Pasom.engine.lib.dir`, so `./gradlew jvmTest` on a bare JDK never needs the library. The NLL
test is **self-oracled** (finite and below `ln(n_vocab)`), not a comparison with another implementation; its text is
`conformance/nll.txt` (source in `conformance/nll.SOURCE.txt`).

## Invariants this package keeps

No network call in `engine/` (the engine loads local files only; the symbol check runs on every built library). `:core:*` stays pure JVM.
No KMP, no GMS. `NoopEngine` remains wherever the native library is absent. Nothing here is signed; every artifact is `-UNSIGNED-not-for-release`.
