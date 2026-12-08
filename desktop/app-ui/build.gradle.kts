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

dependencies {
    implementation(project(":node-core"))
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
    // UI tests render real scenes; a cached result would prove nothing about this host.
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }
    maxParallelForks = 1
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
