// :engine:conformance (engine/conformance): native conformance and server E2E tests for LlamaLocalEngine.
// Everything runs in the `engineTest` task, which is enabled ONLY with -Pasom.engine.lib.dir=<staged native dir>, so a build on
// a bare JDK never needs the native library. The plain `test` task of this project has no tests.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    testImplementation(project(":engine:jni"))
    testImplementation(project(":server"))
    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlinx.coroutines.test)
    // The custom engineTest task is not the plugin's `test`, so the JUnit 5 engine is put on its classpath explicitly.
    testRuntimeOnly(libs.junit.jupiter.engine)
}

tasks.test {
    // useJUnitPlatform() here makes the Kotlin plugin resolve kotlin-test to its JUnit 5 variant for the whole test classpath.
    useJUnitPlatform()
    enabled = false
}

val engineTest = tasks.register<Test>("engineTest") {
    group = "verification"
    description = "Real-inference conformance and server E2E tests (needs -Pasom.engine.lib.dir and -Pasom.ci.models.dir)."
    val libDir = providers.gradleProperty("asom.engine.lib.dir")
    onlyIf("asom.engine.lib.dir is set") { libDir.isPresent }
    useJUnitPlatform()
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    // The tests read their inputs from system properties; each is forwarded only when given.
    listOf("asom.engine.lib.dir", "asom.ci.models.dir", "asom.ci.instruct", "asom.e2e.port", "asom.engine.threads", "asom.expect.avx2").forEach { name ->
        providers.gradleProperty(name).orNull?.let { systemProperty(name, it) }
    }
    // The explicit 127.0.0.1:11435 proof is opt-in: its own class is excluded unless -Pasom.e2e.port is given.
    if (providers.gradleProperty("asom.e2e.port").isPresent) {
        filter { includeTestsMatching("*Port11435E2ETest") }
    } else {
        filter { excludeTestsMatching("*Port11435E2ETest") }
    }
    systemProperty("asom.conformance.dir", layout.projectDirectory.asFile.absolutePath)
    // The native engine and the loopback server are real: never reuse an up-to-date result or the build cache.
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }
    testLogging {
        showStandardStreams = true
        events("passed", "failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
