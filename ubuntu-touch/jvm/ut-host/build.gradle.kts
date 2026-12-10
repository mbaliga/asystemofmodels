plugins {
    alias(libs.plugins.kotlin.jvm)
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
    api(project(":node-core"))
    // S3 (s3-ubuntu-touch): the promoted modules. The listener and the dialler live ONLY in :core:mesh behind MeshNode (never in ut-host's own sources).
    api(project(":core:contract"))
    api(project(":core:manifest"))
    api(project(":core:mesh"))
    api(project(":core:mesh-router"))
    // The pairing QR is rendered to a PNG over stdio (pure Java).
    implementation(libs.zxing.core)
    // Only for its family checkers M01-M03 (pure, no listener); the self-test never calls a server-driven family. ERR-UT3-1: it still pulls the lab json.
    implementation(project(":conformance-runner"))
    testImplementation(libs.kotlin.test)
    // the loopback sentinel and in-memory ports of the mesh testkit (test only; never in the shipped jar)
    testImplementation(testFixtures(project(":core:mesh")))
}

val repoRoot: File = rootProject.projectDir.parentFile.parentFile

// The self-test re-runs the lab's M01-M03 vector files inside the shipped jar; only those files are bundled, with a list
// file so the jar can be enumerated without scanning it.
val vectorRoot: File = repoRoot.resolve("lab/conformance")
val vectorGlobs = listOf("json/M01*.json", "manifest/M01*.json", "manifest/M02*.json", "manifest/M03*.json")
val generatedResources = layout.buildDirectory.dir("generated/utResources")

val utVectorList = tasks.register("utVectorList") {
    inputs.files(fileTree(vectorRoot) { include(vectorGlobs) })
    outputs.dir(generatedResources)
    doLast {
        val names = fileTree(vectorRoot) { include(vectorGlobs) }.files.map { it.relativeTo(vectorRoot).invariantSeparatorsPath }.sorted()
        check(names.size == 5) { "expected 5 vector files (M01 x2, M02, M03 x2), found $names" }
        val out = generatedResources.get().file("asom-ut/vectors/FILES.txt").asFile
        out.parentFile.mkdirs()
        out.writeText(names.joinToString("\n") + "\n")
    }
}

sourceSets.main { resources.srcDir(generatedResources) }

tasks.processResources {
    dependsOn(utVectorList)
    from(vectorRoot) {
        include(vectorGlobs)
        include("VERSION")
        into("asom-ut/vectors")
    }
}

tasks.test {
    useJUnitPlatform()
    systemProperty("asom.repoRoot", repoRoot.absolutePath)
    // loopback is allowed only with the sentinel class on the class path AND this flag (D-S3-6); this task has the sentinel (testFixtures)
    systemProperty("asom.mesh.testLoopback", "true")
    systemProperty("asom.utRoot", repoRoot.resolve("ubuntu-touch").absolutePath)
    val cp = sourceSets.test.get().runtimeClasspath
    doFirst { systemProperty("asom.testClasspath", cp.asPath) }
    testLogging {
        showStandardStreams = true
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
    // The tests fork JVMs and read vector files outside the source set: a cached or up-to-date result proves nothing.
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }
    maxParallelForks = 1
}

val utNodeJar = tasks.register<Jar>("utNodeJar") {
    group = "build"
    description = "The node jar that ships in the click. UNSIGNED, not for release."
    archiveFileName.set("asom-ut-node.jar")
    outputs.upToDateWhen { false }
    destinationDirectory.set(layout.buildDirectory.dir("libs"))
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    manifest {
        attributes("Main-Class" to "xyz.mdhv.asom.ut.MainKt")
    }
    from(sourceSets.main.get().output)
    dependsOn(configurations.runtimeClasspath)
    from({ configurations.runtimeClasspath.get().filter { it.name.endsWith(".jar") }.map { zipTree(it) } })
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/INDEX.LIST", "module-info.class")
    // :node-core and :conformance-runner bring the whole v1 server with them (ktor, okhttp, kotlin-reflect, coroutines, logging). The
    // host never loads any of it, and it is most of the jar, so it stays out. EXCEPT kotlinx.coroutines (S2): the llama.cpp engine and the
    // model services run on it, so it ships. `--selftest`, `--fake-ui` and a `--profile=ut`
    // session are run from THIS jar by tools/check_jar.sh: a class it needed and could not find would fail there, not on a phone.
    exclude(
        "io/ktor/**", "kotlin/reflect/full/**", "kotlin/reflect/jvm/**", "kotlinx/io/**", "okhttp3/**", "okio/**", "org/fusesource/**",
        "com/typesafe/**", "org/slf4j/**", "org/jline/**", "xyz/mdhv/asom/server/**", "META-INF/native/**", "META-INF/proguard/**",
        // S3: JNA comes with :node-core for the desktop's tty handoff; the phone never loads it (about 1 MB of native stubs per OS).
        "com/sun/jna/**",
    )
}
