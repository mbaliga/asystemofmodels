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
    ":server" to "../server",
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

// S2 ENGINE (s2-engine-jvm): map the llama.cpp JNI engine by directory so wave-3 packages can depend on :engine:jni.
// ':engine' is engine/ (its build.gradle.kts is inert: comments only, enforced by engine/tools/check_inert_build_script.py).
// :engine:jni needs :core:inference-api and :core:catalogue, mapped above under their root paths.
// Written as plain include + projectDir statements (the pattern of the include lines above); desktop/tools/check_law.py reads only the
// `"path" to "dir"` map form, so it does not yet know these two projects: see engine/ERRATA.md ERR-ENG-5.
include(":engine")
project(":engine").projectDir = file("../engine")
include(":engine:jni")
project(":engine:jni").projectDir = file("../engine/jni")
