// desktop/app-ui: the Compose for Desktop UI (S1). KMP RULE (owner decision OD-1): ONLY kotlin("jvm"), the Compose compiler
// plugin and `application` are applied. Never the Kotlin multiplatform plugin or the JetBrains Compose Gradle plugin; no
// expect/actual declarations (tools/check_no_kmp.py enforces this).
// Compose artifacts are named by explicit coordinates and pinned here, not in the (protected) root version catalogue.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.compose)
    application
}

val cmp = "1.8.2"

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// The Skiko / Compose native runtime for THIS host, chosen at build time.
val osName = System.getProperty("os.name").lowercase()
val osArch = System.getProperty("os.arch").lowercase()
val isArm = osArch == "aarch64" || osArch == "arm64"
val nativeTarget = when {
    osName.contains("win") -> if (isArm) "windows-arm64" else "windows-x64"
    osName.contains("mac") || osName.contains("darwin") -> if (isArm) "macos-arm64" else "macos-x64"
    else -> if (isArm) "linux-arm64" else "linux-x64"
}

// S2: the llama.cpp native library staged by engine/tools/build_native.sh|.ps1 (run BEFORE Gradle) is bundled as classpath resources
// xyz/mdhv/asom/engine/native/<os>-<arch>/ (every file plus native-manifest.json with its loadOrder). A missing directory, or
// -Pasom.engine.bundle=false, gives a NoopEngine build: the UI then says "No local engine in this build".
val engineOs = when {
    osName.contains("win") -> "windows"
    osName.contains("mac") || osName.contains("darwin") -> "macos"
    else -> "linux"
}
val engineArch = if (isArm) "aarch64" else "x86_64"
val enginePlatform = "$engineOs-$engineArch"
val engineNativeDir = rootProject.projectDir.parentFile.resolve("engine/build/native/$enginePlatform")
val bundleRequested = providers.gradleProperty("asom.engine.bundle").map { it != "false" }.getOrElse(true)
val bundleActive = bundleRequested && engineNativeDir.isDirectory && engineNativeDir.resolve("native-manifest.json").isFile
val engineResources = layout.buildDirectory.dir("generated/engineNative")

val bundleEngineNative = tasks.register<Sync>("bundleEngineNative") {
    group = "build"
    description = "Copies engine/build/native/$enginePlatform into the app resources (NoopEngine build when absent)."
    into(engineResources)
    if (bundleActive) {
        into("xyz/mdhv/asom/engine/native/$enginePlatform") { from(engineNativeDir) }
    }
    doLast {
        logger.lifecycle(
            if (bundleActive) "bundleEngineNative: bundled $engineNativeDir as $enginePlatform"
            else "bundleEngineNative: NOTHING bundled (requested=$bundleRequested, dir exists=${engineNativeDir.isDirectory}): this is a NoopEngine build",
        )
    }
}
sourceSets.main { resources.srcDir(engineResources) }
tasks.processResources { dependsOn(bundleEngineNative) }

dependencies {
    implementation(project(":node-core"))
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)
    implementation("org.jetbrains.compose.runtime:runtime-desktop:$cmp")
    implementation("org.jetbrains.compose.foundation:foundation-desktop:$cmp")
    implementation("org.jetbrains.compose.material3:material3-desktop:$cmp")
    implementation("org.jetbrains.compose.ui:ui-desktop:$cmp")
    runtimeOnly("org.jetbrains.compose.desktop:desktop-jvm-$nativeTarget:$cmp")

    testImplementation("org.jetbrains.compose.ui:ui-test-junit4-desktop:$cmp")
    testImplementation("junit:junit:4.13.2")
}

application {
    mainClass.set("xyz.mdhv.asom.desktop.ui.MainKt")
    applicationName = "asom-ui"
}

tasks.test {
    systemProperty("asom.moduleDir", projectDir.absolutePath)
    systemProperty("asom.repoRoot", rootProject.projectDir.parentFile.absolutePath)
    // The extraction cache of the native library lives in the build dir, not in the user's cache.
    systemProperty("asom.engine.cache.dir", layout.buildDirectory.dir("engine-cache").get().asFile.absolutePath)
    // UI tests render real scenes; a cached result would prove nothing about this host.
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }
    maxParallelForks = 1
    // The one-click E2E downloads a real model from Hugging Face: it runs only in `oneClickE2E`.
    exclude("**/OneClickE2ETest*")
}

// Headless one-click end-to-end: Models -> consent -> real Hugging Face download of stories15m through the product downloader
// (a ledger row per hop) -> sha256 -> Load & verify (C1-C3) -> Try -> tamper refused -> ledger failure refused -> screenshots.
// Real network and real in-process inference: on a CI runner this is E4, VIRTUALIZED - NOT DEVICE EVIDENCE.
tasks.register<Test>("oneClickE2E") {
    group = "verification"
    description = "Real-network, real-inference one-click end-to-end test (use xvfb-run on Linux)."
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    filter { includeTestsMatching("*OneClickE2ETest") }
    systemProperty("asom.moduleDir", projectDir.absolutePath)
    systemProperty("asom.repoRoot", rootProject.projectDir.parentFile.absolutePath)
    systemProperty("asom.engine.cache.dir", layout.buildDirectory.dir("engine-cache").get().asFile.absolutePath)
    systemProperty("asom.ci.allowCiOnly", "true")
    systemProperty("asom.e2e", "true")
    systemProperty("asom.e2e.dir", layout.buildDirectory.dir("e2e").get().asFile.absolutePath)
    // The native library is expected iff it was bundled; -Pasom.e2e.expectEngine=false for a NoopEngine build.
    systemProperty("asom.e2e.expectEngine", providers.gradleProperty("asom.e2e.expectEngine").getOrElse(bundleActive.toString()))
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }
    maxParallelForks = 1
    testLogging {
        showStandardStreams = true
        events("passed", "failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

// A generated resource carrying the build sha (or "unknown"): the About screen reads it.
val genBuildInfo = tasks.register("genBuildInfo") {
    val out = layout.buildDirectory.dir("generated/buildinfo")
    val sha = providers.environmentVariable("GITHUB_SHA").orElse("unknown")
    inputs.property("sha", sha)
    outputs.dir(out)
    doLast {
        val f = out.get().file("asom-ui-build.txt").asFile
        f.parentFile.mkdirs()
        f.writeText(sha.get().trim() + "\n")
    }
}
sourceSets.main { resources.srcDir(genBuildInfo) }
