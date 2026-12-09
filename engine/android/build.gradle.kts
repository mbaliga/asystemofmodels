// :engine:android (engine/android): the NDK build of the asom_engine native library as an Android library (AAR).
// It contains NO Kotlin code: only the native build and a manifest with no permissions. The Android glue (MemoryProbe,
// NativeLoader.backendDir = applicationInfo.nativeLibraryDir) lives in the consuming apps. api(:engine:jni) brings the Kotlin binding.
//
// CONSUMING APPS MUST set `packaging { jniLibs { useLegacyPackaging = true } }`. Without it the ggml DL CPU-variant .so files
// are not extracted to nativeLibraryDir, ggml_backend_load_all_from_path finds no CPU backend and the engine is unusable.
// No GMS, no INTERNET permission.
plugins {
    alias(libs.plugins.android.library)
}

// The newest ndk;27.* that `sdkmanager --list` showed when this was written: r27d. Installed with
//   sdkmanager "ndk;27.3.13750724" "cmake;3.22.1"
val engineNdkVersion = "27.3.13750724"

android {
    namespace = "xyz.mdhv.asom.engine.android"
    compileSdk = 35
    ndkVersion = engineNdkVersion

    defaultConfig {
        minSdk = 29
        externalNativeBuild {
            cmake {
                arguments(
                    "-DLLAMA_SRC_DIR=" + layout.buildDirectory.dir("llama-src").get().asFile.absolutePath,
                    "-DANDROID_STL=c++_shared",
                    "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON",
                )
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("../native/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildTypes {
        release {
            ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
        }
        debug {
            // The emulator ABI is debug only.
            ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs { useLegacyPackaging = true }
    }
}

dependencies {
    api(project(":engine:jni"))
}

// llama.cpp is fetched by the lock (tools/engine/fetch_llama.py), never committed. It lands under build/.
val fetchLlama = tasks.register<Exec>("fetchLlama") {
    group = "build"
    description = "Fetch the llama.cpp tree pinned in engine/llama.lock (commit and tree verified)."
    val lock = layout.projectDirectory.file("../llama.lock")
    val fetcher = layout.projectDirectory.file("../../tools/engine/fetch_llama.py")
    val dest = layout.buildDirectory.dir("llama-src")
    inputs.file(lock)
    inputs.file(fetcher)
    outputs.dir(dest)
    doFirst { dest.get().asFile.deleteRecursively() }
    commandLine("python3", "-I", fetcher.asFile.absolutePath, "--lock", lock.asFile.absolutePath, "--dest", dest.get().asFile.absolutePath)
}
tasks.named("preBuild") { dependsOn(fetchLlama) }
