plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    `java-test-fixtures`
    application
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

application {
    applicationName = "asom-loadgen"
    mainClass.set("xyz.mdhv.asom.loadgen.MainKt")
    applicationDefaultJvmArgs = listOf("-Dfile.encoding=UTF-8", "-XX:-CreateCoredumpOnCrash", "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED")
}

// The load generator reaches its LOCAL node only through :node-core's control client (the host module found by ServiceLoader), and replays the router's trace with
// :core:mesh-router. Nothing else (desktop/tools/check_law.py row `loadgen`). The host module (:node on Linux, the Windows and macOS hosts) is added to the class path by
// tools/mesh/package_loadgen.sh, never by a project dependency here.
dependencies {
    api(project(":node-core"))
    api(project(":core:mesh-router"))
    api(project(":core:contract"))
    implementation(libs.kotlinx.serialization.json)

    // The fleet launcher (TEST ONLY, never in a package): the real node wiring with the frame tap and the real interfaces, for the hosted multi-node job.
    testFixturesApi(testFixtures(project(":node-core")))
    testFixturesImplementation(libs.kotlin.test)

    testImplementation(libs.kotlin.test)
}

tasks.test {
    useJUnitPlatform()
    systemProperty("asom.fixtures", layout.projectDirectory.dir("src/test/resources/fixtures").asFile.absolutePath)
    systemProperty("asom.repoRoot", rootProject.projectDir.parentFile.absolutePath)
    systemProperty("asom.report", layout.buildDirectory.file("reports/desktop/report.txt").get().asFile.absolutePath)
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }
    doFirst { layout.buildDirectory.file("reports/desktop/report.txt").get().asFile.apply { parentFile.mkdirs(); delete() } }
    maxParallelForks = 1
}

// :loadgen:fleetkitInstall. TEST ONLY: the fleet node launcher plus the node-core and mesh testkits (loopback sentinel, frame tap, scripted lender engine) as plain jars,
// appended to an installed node's class path by the CI command line of tools/mesh/fleet_run.py. Never part of a package (check-no-testkit.py scans every artifact).
val fleetkitInstall = tasks.register<Sync>("fleetkitInstall") {
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    into(layout.buildDirectory.dir("fleetkit"))
    from(tasks.named<Jar>("testFixturesJar")) { into("lib") }
    from(configurations.named("testFixturesRuntimeClasspath")) { into("lib") }
}
tasks.register<Zip>("fleetkitDist") {
    group = "distribution"
    description = "asom-fleetkit-UNSIGNED-not-for-release.zip: the test-only fleet node launcher (frame tap, real interfaces); never shipped"
    archiveFileName.set("asom-fleetkit-UNSIGNED-not-for-release.zip")
    destinationDirectory.set(layout.buildDirectory.dir("fleetkit-dist"))
    from(fleetkitInstall.map { it.destinationDir })
    doLast { println("fleetkitDist: ${archiveFile.get().asFile.name} (UNSIGNED, not for release)") }
}
