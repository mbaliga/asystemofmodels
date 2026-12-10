import java.util.zip.ZipFile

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

// ShippedJarHasNoTestkit: the main jar never contains the testkit package, the frame tap or the loopback sentinel (D-S3-6).
val shippedJarHasNoTestkit = tasks.register("shippedJarHasNoTestkit") {
    group = "verification"
    val jarTask = tasks.named<Jar>("jar")
    dependsOn(jarTask)
    doLast {
        val jar = jarTask.get().archiveFile.get().asFile
        val names = ZipFile(jar).use { z -> z.entries().toList().map { it.name } }
        val bad = names.filter { it.contains("/testkit/") || it.contains("FrameTap") || it.contains("TestOnlySentinel") || it.contains("TestLenderMain") || it.contains("W08ServerMain") }
        check(bad.isEmpty()) { "the shipped jar contains test-only classes: $bad" }
        println("shippedJarHasNoTestkit: ${jar.name} has ${names.size} entries, 0 testkit/FrameTap/sentinel")
    }
}
tasks.named("check") { dependsOn(shippedJarHasNoTestkit) }

// The test-only kit as a labelled, unsigned artifact for the hosted multi-node jobs (S3_PLAN 7.1). Never part of a release.
tasks.register<Zip>("testkitDist") {
    group = "distribution"
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    archiveFileName.set("mesh-testkit-UNSIGNED-not-for-release.zip")
    destinationDirectory.set(layout.buildDirectory.dir("testkit-dist"))
    val fixturesJar = tasks.named<Jar>("testFixturesJar")
    dependsOn(fixturesJar)
    from(fixturesJar) { into("lib") }
    from(configurations.named("testFixturesRuntimeClasspath")) { into("lib") }
    from(tasks.named<Jar>("jar")) { into("lib") }
    from(layout.projectDirectory.dir("src/testFixtures/resources")) { into("conformance") }
    // the labelled launchers: TestLenderMain (a lender or a requester node with a fake engine) and W08ServerMain (W08 against a real node)
    from(layout.projectDirectory.dir("src/testkit-bin")) { into("bin"); filePermissions { unix("rwxr-xr-x") } }
    doLast { println("testkitDist: ${archiveFile.get().asFile.name} (UNSIGNED, not for release)") }
}
