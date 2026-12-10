pluginManagement {
    repositories {
        maven("https://maven-central.storage-download.googleapis.com/maven2/") // Google-hosted Maven Central mirror, first: hosted CI hit HTTP 429 from repo.maven.apache.org
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        maven("https://maven-central.storage-download.googleapis.com/maven2/") // Google-hosted Maven Central mirror, first: hosted CI hit HTTP 429 from repo.maven.apache.org
        google()
        mavenCentral()
    }
}

rootProject.name = "asystemofmodels"

// Pure-JVM modules — always included. These MUST build and test on a bare JDK
// with no Android SDK present (ASOM_BUILD_BRIEF.md §3, "pure-JVM-first law").
include(":core:contract")
include(":core:catalogue")
include(":core:routing")
include(":core:inference-api")
include(":core:manifest")
include(":core:mesh")
include(":core:mesh-router")
include(":server")

// Android modules — included only when an Android SDK is available.
// This keeps `./gradlew :server:test` working on a bare JDK (e.g. the Deck
// distrobox). CI runners and any machine with ANDROID_HOME / local.properties
// sdk.dir get the full build.
val localProps = file("local.properties")
val hasSdkDir = localProps.exists() && localProps.readLines().any { it.trim().startsWith("sdk.dir") }
val hasAndroidSdk = hasSdkDir ||
    !System.getenv("ANDROID_HOME").isNullOrBlank() ||
    !System.getenv("ANDROID_SDK_ROOT").isNullOrBlank()

if (hasAndroidSdk) {
    include(":vault")
    include(":pairing")
    include(":storage")
    include(":ledger")
    // S3 (s3-android-wear): the Android half of the mesh (Keystore NIK/leaf, platform TLS, interfaces, Room registry and sink).
    include(":mesh-android")
    include(":app")
    include(":wear")
    include(":client")
    include(":client-cloud")
    include(":sample-client")

    // S2 (s2-android-wear): the on-device engine. ':engine' is engine/ as an inert parent project (its build script is
    // comments only) and ':engine:jni' is the pure-JVM binding (no NDK). Both are mapped by directory, never includeBuild.
    include(":engine")
    project(":engine").projectDir = file("engine")
    include(":engine:jni")
    project(":engine:jni").projectDir = file("engine/jni")

    // The native AAR is OPT-IN (-Pasom.engine.native=true or ASOM_ENGINE_NATIVE=1). Without it no NDK is touched, no
    // llama.cpp is fetched, no .so is packaged, and :app / :wear run NoopEngine exactly as in S1.
    val engineNative = providers.gradleProperty("asom.engine.native").orNull == "true" ||
        System.getenv("ASOM_ENGINE_NATIVE") == "1"
    if (engineNative) {
        include(":engine:android")
        project(":engine:android").projectDir = file("engine/android")
    }
} else {
    logger.lifecycle("asom: no Android SDK detected — Android modules excluded (pure-JVM mode).")
}
