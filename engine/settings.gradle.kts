// engine/settings.gradle.kts: a SEPARATE build (the pattern of desktop/settings.gradle.kts). It never evaluates
// ../settings.gradle.kts and never uses includeBuild (no composite fallback, ever).
//
// Other builds (desktop/, ubuntu-touch/jvm/) map ':engine' -> engine/ and ':engine:jni' -> engine/jni by directory, so
// engine/build.gradle.kts must stay INERT (comments only; engine/tools/check_inert_build_script.py enforces it).
pluginManagement {
    repositories {
        maven("https://maven-central.storage-download.googleapis.com/maven2/") // Google-hosted Maven Central mirror, first: hosted CI hit HTTP 429 from repo.maven.apache.org
        google() // AGP for :engine:android (only resolved when an Android SDK is detected)
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        maven("https://maven-central.storage-download.googleapis.com/maven2/") // Google-hosted Maven Central mirror, first: hosted CI hit HTTP 429 from repo.maven.apache.org
        google()
        mavenCentral()
    }
    versionCatalogs {
        create("libs") { from(files("../gradle/libs.versions.toml")) }
    }
}

rootProject.name = "asom-engine"

// The pure-JVM root projects, mapped by directory under their ROOT project paths (server/build.gradle.kts and the
// others refer to project(":core:contract") and so on).
val mappedRoot = linkedMapOf(
    ":core" to "../core",
    ":core:contract" to "../core/contract",
    ":core:catalogue" to "../core/catalogue",
    ":core:routing" to "../core/routing",
    ":core:inference-api" to "../core/inference-api",
    // S3 (s3-mesh-router): `:server` now depends on `:core:mesh-router`, which depends on `:core:manifest` and `:core:mesh`. Pure JVM, mapped under their ROOT paths.
    ":core:manifest" to "../core/manifest",
    ":core:mesh" to "../core/mesh",
    ":core:mesh-router" to "../core/mesh-router",
    ":server" to "../server",
)
mappedRoot.forEach { (path, dir) ->
    include(path)
    project(path).projectDir = file(dir)
}

// ':engine' is the root project of THIS build (other builds map it to engine/ as a parent project). The intermediate
// project of ':engine:jni' needs a directory that exists; 'native' has no build file, so it stays inert here.
include(":engine")
project(":engine").projectDir = file("native")
include(":engine:jni")
project(":engine:jni").projectDir = file("jni")
include(":engine:conformance")
project(":engine:conformance").projectDir = file("conformance")

// Root detection of an Android SDK (root settings.gradle.kts): local.properties sdk.dir, ANDROID_HOME or ANDROID_SDK_ROOT.
val localProps = file("../local.properties")
val hasSdkDir = localProps.exists() && localProps.readLines().any { it.trim().startsWith("sdk.dir") }
val hasAndroidSdk = hasSdkDir ||
    !System.getenv("ANDROID_HOME").isNullOrBlank() ||
    !System.getenv("ANDROID_SDK_ROOT").isNullOrBlank()
if (hasAndroidSdk) {
    include(":engine:android")
    project(":engine:android").projectDir = file("android")
} else {
    logger.lifecycle("asom-engine: no Android SDK detected, :engine:android excluded (pure-JVM mode).")
}

// The mapped root projects must never write into ../core/*/build or ../server/build.
gradle.beforeProject {
    if (path in mappedRoot.keys) {
        layout.buildDirectory.set(rootProject.layout.buildDirectory.dir("mapped/" + path.removePrefix(":").replace(':', '_')))
    }
}
