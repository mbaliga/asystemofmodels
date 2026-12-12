plugins {
    alias(libs.plugins.kotlin.jvm)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

// The lab build has its own `:mesh-router` (also mesh-router.jar): distinct jar names, or the lab runner's installDist sees a duplicate entry (CI 2026-12-10).
base {
    archivesName.set("core-mesh-router")
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// :core:mesh-router is pure JVM (no android.*). S3 s3-mesh-router: the mesh router promoted from lab/mesh-router plus load balancing,
// AD-14 advice, trace/replay and the MeshPipeline. Deps per the S3 brief section 4 row (ratification pending OD-5).
dependencies {
    api(project(":core:contract"))
    api(project(":core:catalogue"))
    api(project(":core:routing"))
    api(project(":core:inference-api"))
    api(project(":core:manifest"))
    api(project(":core:mesh"))
    api(libs.kotlinx.serialization.json)
    api(libs.kotlinx.coroutines.core)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(testFixtures(project(":core:mesh")))
    testImplementation(testFixtures(project(":core:manifest")))
}

tasks.test {
    useJUnitPlatform()
    // The laws print `RL<n> iterations: <count> violations: <count>`; never report a cached result as a pass.
    testLogging {
        showStandardStreams = true
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }
    systemProperty("asom.repoRoot", projectDir.resolve("../..").canonicalPath)
    systemProperty("asom.conformanceDir", projectDir.resolve("../../lab/conformance").canonicalPath)
}
