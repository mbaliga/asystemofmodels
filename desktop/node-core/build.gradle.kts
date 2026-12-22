plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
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

dependencies {
    api(project(":core:contract"))
    api(project(":core:catalogue"))
    api(project(":core:routing"))
    api(project(":core:inference-api"))
    api(project(":server"))
    // S2: the llama.cpp JNI engine (pure JVM). With no native library present the node wires NoopEngine.
    api(project(":engine:jni"))
    // S3 (s3-desktop): the mesh library (FileNikStore, LeafIssuer, MeshNode, JvmInterfaceProvider) and the manifest seam (NikSigner). Pure JVM.
    api(project(":core:mesh"))
    api(project(":core:manifest"))
    api(project(":core:mesh-router"))
    // S3 (s3-desktop): JNA (same coordinates and version as :packaging:windows:winplatform) for the Unix tty handoff in :node (SCM_RIGHTS, SO_PEERCRED pid,
    // termios on the handed terminal). `api` because :node's control transport uses it; nothing loads a native library until the handoff is used.
    api("net.java.dev.jna:jna:5.19.1")
    // S3 (s3-desktop): the pairing QR is rendered as UTF-8 half blocks in the terminal. zxing-core is pure Java (the version is the repo catalogue's).
    implementation(libs.zxing.core)

    // S3 test kit (D-S3-6): the launcher the real-process tests start, the scripted lender engine and the frame tap. testFixtures only: never in the shipped jar.
    testFixturesApi(testFixtures(project(":core:mesh")))
    testFixturesImplementation(libs.kotlin.test)

    testImplementation(libs.kotlin.test)
    // the loopback sentinel, scripted lender engine and in-memory ports of the mesh testkit (test only; never in a shipped jar)
    testImplementation(testFixtures(project(":core:mesh")))
    testImplementation(libs.kotlinx.coroutines.test)
}

// The provider table of the desktop node (ProviderSeam): the committed fixture catalogue, as a resource. The owner's CATALOGUE_URL is OWNER-FILL, so the fixture is the table.
tasks.processResources {
    from(file("$projectDir/../../fixtures/catalogue.v1.json")) {
        into("xyz/mdhv/asom/desktop/provider")
        rename { "providers.v1.json" }
    }
}

tasks.test {
    useJUnitPlatform()
    // loopback is allowed only with the sentinel class on the class path AND this flag (D-S3-6); this task has the sentinel (testFixtures)
    systemProperty("asom.mesh.testLoopback", "true")
    systemProperty("asom.repoRoot", rootProject.projectDir.parentFile.absolutePath)
    systemProperty("asom.moduleDir", projectDir.absolutePath)
    // The native-engine tests (the advisor's second engine, E5) run only where the native library was built (engine/tools/build_native.sh) and a model was fetched
    // (engine/tools/fetch_ci_model.py): ASOM_ENGINE_LIB_DIR is the staged library directory and ASOM_ENGINE_MODELS a ModelLayout root. Absent: those tests are SKIPPED (the count shows it).
    System.getenv("ASOM_ENGINE_LIB_DIR")?.takeIf { it.isNotBlank() }?.let { systemProperty("asom.engine.lib.dir", it) }
    System.getenv("ASOM_ENGINE_MODELS")?.takeIf { it.isNotBlank() }?.let { systemProperty("asom.engine.models", it) }
    systemProperty("asom.report", layout.buildDirectory.file("reports/desktop/report.txt").get().asFile.absolutePath)
    // The forked-JVM harnesses need the test runtime classpath as a plain string.
    val cp = sourceSets.test.get().runtimeClasspath
    doFirst { systemProperty("asom.testClasspath", cp.asPath) }
    // These tests fork JVMs and read files outside the source set, so a cached or up-to-date result proves nothing.
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }
    // A report file per run; the aggregate desktopTest task prints it.
    doFirst { layout.buildDirectory.file("reports/desktop/report.txt").get().asFile.apply { parentFile.mkdirs(); delete() } }
    maxParallelForks = 1
}

// :node-core:testkitInstall / :node-core:testkitDist. The test-only node launcher (NodeTestLauncher) with the mesh testkit (loopback sentinel, frame tap, scripted lender engine) as
// plain jars. It is NOT part of any package: the packaging check refuses a testkit, FrameTap or sentinel class in a shipped artifact, and the launchers have no classpath hook.
val testkitInstall = tasks.register<Sync>("testkitInstall") {
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    into(layout.buildDirectory.dir("testkit"))
    from(tasks.named<Jar>("jar")) { into("lib") }
    from(tasks.named<Jar>("testFixturesJar")) { into("lib") }
    from(configurations.named("testFixturesRuntimeClasspath")) { into("lib") }
    from(layout.projectDirectory.dir("src/testkit-bin")) { into("bin"); filePermissions { unix("rwxr-xr-x") } }
}
tasks.register<Zip>("testkitDist") {
    group = "distribution"
    description = "asom-node-testkit-UNSIGNED-not-for-release.zip: the test-only node launcher and mesh testkit (never shipped)"
    archiveFileName.set("asom-node-testkit-UNSIGNED-not-for-release.zip")
    destinationDirectory.set(layout.buildDirectory.dir("testkit-dist"))
    from(testkitInstall.map { it.destinationDir })
    doLast { println("testkitDist: ${archiveFile.get().asFile.name} (UNSIGNED, not for release)") }
}
