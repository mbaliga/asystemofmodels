plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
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
    applicationName = "asom-node"
    mainClass.set("xyz.mdhv.asom.desktop.MainKt")
    // --add-opens: the Unix tty handoff reads the descriptor number of its own socket channel (JNA sendmsg/recvmsg); without it every trust-raising verb stays FORBIDDEN.
    applicationDefaultJvmArgs = listOf("-Dfile.encoding=UTF-8", "-XX:-CreateCoredumpOnCrash", "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED")
}

dependencies {
    api(project(":node-core"))
    // No third-party runtime dependency beyond what :node-core and :server already bring.
    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(testFixtures(project(":node-core")))
}

// The shipped launchers carry no option-variable hook: Gradle's stock scripts append $JAVA_OPTS and $<APP>_OPTS to the JVM command line, which would let the environment
// add -javaagent:, -Xbootclasspath/a: or -Dasom.* switches (packaging/check-no-testkit.py flags exactly that). Their default JVM options stay; the variables go.
fun CreateStartScripts.stripOptionHooks() {
    doLast {
        val sh = Regex("""\s[$]JAVA_OPTS\s[$][A-Z_]+_OPTS""")
        val bat = Regex("""\s%JAVA_OPTS%\s+%[A-Z_]+_OPTS%""")
        val s = unixScript.readText().let { t -> sh.replace(t, "") }
            .lineSequence().filterNot { it.trimStart().startsWith("#") && it.contains("_OPTS") }.joinToString("\n")
        val b = windowsScript.readText().let { t -> bat.replace(t, "") }
            .lineSequence().filterNot { it.trimStart().startsWith("@rem") && it.contains("_OPTS") }.joinToString("\n")
        check(!Regex("""[$%][{]?JAVA_OPTS""").containsMatchIn(s + b)) { "a launcher still expands JAVA_OPTS" }
        unixScript.writeText(s)
        windowsScript.writeText(b)
    }
}
tasks.named<CreateStartScripts>("startScripts") { stripOptionHooks() }

// The second launcher, `asom` (the owner CLI), shares the runtime classpath of `asom-node`.
val cliStartScripts = tasks.register<CreateStartScripts>("cliStartScripts") {
    applicationName = "asom"
    mainClass.set("xyz.mdhv.asom.desktop.cli.AsomCliMainKt")
    outputDir = layout.buildDirectory.dir("cliScripts").get().asFile
    classpath = tasks.named<CreateStartScripts>("startScripts").get().classpath
    defaultJvmOpts = listOf("-Dfile.encoding=UTF-8", "-XX:-CreateCoredumpOnCrash", "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED")
    stripOptionHooks()
}
distributions {
    main {
        contents {
            from(cliStartScripts) { into("bin") }
        }
    }
}

// The test-only node: :node-core's testkit (launcher, scripted engine, frame tap, loopback sentinel) plus this module's Linux host. Never part of a package (D-S3-6).
val nodeTestkit = tasks.register<Sync>("testkitInstall") {
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    dependsOn(":node-core:testkitInstall")
    into(layout.buildDirectory.dir("testkit"))
    from(project(":node-core").layout.buildDirectory.dir("testkit"))
    from(tasks.named<Jar>("jar")) { into("lib") }
    from(configurations.named("runtimeClasspath")) { into("lib") }
}
tasks.register<Zip>("testkitDist") {
    group = "distribution"
    description = "asom-node-testkit-linux-UNSIGNED-not-for-release.zip: the test-only node with the Linux host (never shipped)"
    archiveFileName.set("asom-node-testkit-linux-UNSIGNED-not-for-release.zip")
    destinationDirectory.set(layout.buildDirectory.dir("testkit-dist"))
    from(nodeTestkit.map { it.destinationDir })
    doLast { println("testkitDist: ${archiveFile.get().asFile.name} (UNSIGNED, not for release)") }
}

tasks.test {
    useJUnitPlatform()
    jvmArgs("--add-opens=java.base/sun.nio.ch=ALL-UNNAMED")
    systemProperty("asom.repoRoot", rootProject.projectDir.parentFile.absolutePath)
    systemProperty("asom.fixtures", layout.projectDirectory.dir("src/test/resources/fixtures/sysfs").asFile.absolutePath)
    systemProperty("asom.report", layout.buildDirectory.file("reports/desktop/report.txt").get().asFile.absolutePath)
    val cp = sourceSets.test.get().runtimeClasspath
    doFirst { systemProperty("asom.testClasspath", cp.asPath) }
    // The launcher test runs the REAL installed scripts (asom-node, asom), so the distribution must exist first.
    dependsOn(tasks.named("installDist"), nodeTestkit)
    systemProperty("asom.testkitDir", layout.buildDirectory.dir("testkit").get().asFile.absolutePath)
    systemProperty("asom.installDir", layout.buildDirectory.dir("install/asom-node").get().asFile.absolutePath)
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }
    doFirst { layout.buildDirectory.file("reports/desktop/report.txt").get().asFile.apply { parentFile.mkdirs(); delete() } }
    maxParallelForks = 1
}
