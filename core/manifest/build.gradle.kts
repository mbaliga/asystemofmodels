plugins {
    alias(libs.plugins.kotlin.jvm)
    `java-test-fixtures`
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

// The lab build has its own `:manifest` (also manifest.jar): distinct jar names, or the lab runner's installDist sees a duplicate entry (CI 2026-12-10).
base {
    archivesName.set("core-manifest")
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// :core:manifest has no module dependencies (brief §4 row added under owner directive 2026-12-08 S3, D23(a)).
dependencies {
    testImplementation(libs.kotlin.test)
}

tasks.test {
    useJUnitPlatform()
    // The lab vector files (M01..M06) are read IN PLACE; the lab is never a dependency.
    systemProperty("asom.repoRoot", projectDir.resolve("../..").canonicalPath)
    systemProperty("asom.conformanceDir", projectDir.resolve("../../lab/conformance").canonicalPath)
    systemProperty("asom.lab.regen", "false")
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
