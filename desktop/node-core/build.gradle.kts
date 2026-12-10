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

    testImplementation(libs.kotlin.test)
    // the loopback sentinel, scripted lender engine and in-memory ports of the mesh testkit (test only; never in a shipped jar)
    testImplementation(testFixtures(project(":core:mesh")))
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.test {
    useJUnitPlatform()
    // loopback is allowed only with the sentinel class on the class path AND this flag (D-S3-6); this task has the sentinel (testFixtures)
    systemProperty("asom.mesh.testLoopback", "true")
    systemProperty("asom.repoRoot", rootProject.projectDir.parentFile.absolutePath)
    systemProperty("asom.moduleDir", projectDir.absolutePath)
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
