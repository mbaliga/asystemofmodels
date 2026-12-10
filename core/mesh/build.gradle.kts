plugins {
    alias(libs.plugins.kotlin.jvm)
    `java-test-fixtures`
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

// :core:mesh is pure JVM (no android.*, no native). Deps: :core:contract, :core:manifest (brief §4 row added under
// owner directive 2026-12-08 S3, D23(a); ratification pending OD-5).
dependencies {
    api(project(":core:contract"))
    api(project(":core:manifest"))
    testImplementation(libs.kotlin.test)
    testImplementation(testFixtures(project(":core:manifest")))
    testFixturesApi(project(":core:contract"))
    testFixturesApi(project(":core:manifest"))
    testFixturesImplementation(libs.kotlin.test)
    testFixturesApi(testFixtures(project(":core:manifest")))
}

tasks.test {
    useJUnitPlatform()
    // Lab vector files and design docs are read IN PLACE; the lab is never a dependency.
    systemProperty("asom.repoRoot", projectDir.resolve("../..").canonicalPath)
    systemProperty("asom.conformanceDir", projectDir.resolve("../../lab/conformance").canonicalPath)
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
