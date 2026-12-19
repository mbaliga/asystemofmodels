// desktop/settings.gradle.kts: a SEPARATE build. It never evaluates ../settings.gradle.kts and never uses includeBuild
// (PLATFORM_PLAN P3; LAB_SPEC 2.2 mechanism; REVIEW_ROUND3 R3-CONFORMANCE-3: no composite fallback, ever).
pluginManagement {
    repositories {
        maven("https://maven-central.storage-download.googleapis.com/maven2/") // Google-hosted Maven Central mirror, first: hosted CI hit HTTP 429 from repo.maven.apache.org
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        maven("https://maven-central.storage-download.googleapis.com/maven2/") // Google-hosted Maven Central mirror, first: hosted CI hit HTTP 429 from repo.maven.apache.org
        mavenCentral()
        // androidx.collection / androidx.annotation (pulled by Compose Desktop) are not on Maven Central. ERRATA ERR-S1-DK-1.
        google { content { includeGroupByRegex("androidx\\..*") } }
    }
    versionCatalogs {
        create("libs") { from(files("../gradle/libs.versions.toml")) }
    }
}

rootProject.name = "asom-desktop"

// The five pure-JVM root projects, mapped by directory under their ROOT project paths.
// The paths must be identical to the root build's, because server/build.gradle.kts
// refers to project(":core:contract") and so on.
val mapped = linkedMapOf(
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
    // S2 (s2-engine-jvm): the llama.cpp JNI engine; engine/build.gradle.kts is inert (engine/tools/check_inert_build_script.py)
    ":engine" to "../engine",
    ":engine:jni" to "../engine/jni",
)
mapped.forEach { (path, dir) ->
    include(path)
    project(path).projectDir = file(dir)
}

include(":node-core")
include(":node")

// ---- One include line per later track (PLATFORM_PLAN P1). Append-only; do not reorder or edit the lines above. ----
// WINDOWS TRACK adds exactly one line directly below this comment:   include(":packaging:windows:winplatform")
include(":packaging:windows:winplatform")
// MACOS TRACK adds exactly one line directly below this comment:     include(":packaging:macos:macplatform")
include(":packaging:macos:macplatform")

// S1 DESKTOP UI: Compose for Desktop app (kotlin("jvm") + compose compiler plugin only; see desktop/ERRATA.md ERR-S1-DK-1).
include(":app-ui")


// S3 FLEET (s3-fleet): the load generator `asom-loadgen` (control-socket client of the local node; desktop/tools/check_law.py has its dependency row).
include(":loadgen")
