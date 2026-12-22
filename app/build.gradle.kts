plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// The llama.cpp pin shown on the About screen is read from the one lock file at build time (never typed twice).
val llamaLock: Map<String, String> = Regex("\"(\\w+)\":\"([^\"]*)\"").findAll(rootProject.file("engine/llama.lock").readText())
    .associate { it.groupValues[1] to it.groupValues[2] }

android {
    namespace = "xyz.mdhv.asom"
    compileSdk = 35

    defaultConfig {
        applicationId = "xyz.mdhv.asom"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        // Build identity shown on the About screen; local builds say "dev".
        buildConfigField("String", "BUILD_SHA", "\"${System.getenv("GITHUB_SHA")?.take(12) ?: "dev"}\"")
        buildConfigField("String", "LLAMA_TAG", "\"${llamaLock["tag"]}\"")
        buildConfigField("String", "LLAMA_COMMIT", "\"${llamaLock["commit"]?.take(12)}\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        // Robolectric fetches its android-all runtime jars at test time; hosted CI hit HTTP 429/IO errors from
        // repo1.maven.org, so it uses the same Google-hosted Maven Central mirror as the Gradle settings.
        unitTests.all {
            it.systemProperty("robolectric.dependency.repo.url", "https://maven-central.storage-download.googleapis.com/maven2")
            it.systemProperty("robolectric.dependency.repo.id", "google-maven-central-mirror")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // D-S2-9: the ggml DL CPU-variant libraries must be EXTRACTED to nativeLibraryDir, otherwise
    // ggml_backend_load_all_from_path finds no CPU backend and the engine is unusable.
    packaging {
        jniLibs { useLegacyPackaging = true }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":core:contract"))
    implementation(project(":core:catalogue"))
    implementation(project(":core:routing"))
    implementation(project(":core:inference-api"))
    implementation(project(":server"))
    implementation(project(":vault"))
    implementation(project(":pairing"))
    implementation(project(":storage"))
    implementation(project(":ledger"))
    // S3: the Android half of the mesh (Keystore NIK/leaf, platform TLS, interfaces, Room registry, QR on zxing-core). The core testkit is NEVER a dependency.
    implementation(project(":mesh-android"))
    implementation(project(":core:mesh"))
    implementation(project(":core:mesh-router"))
    implementation(project(":core:manifest"))
    // S2: the llama.cpp binding (pure JVM, no NDK). The native AAR is opt-in (-Pasom.engine.native=true).
    implementation(project(":engine:jni"))
    if (findProject(":engine:android") != null) implementation(project(":engine:android"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    // S3: the QR scan (CAMERA, required=false). CameraX only; no ML Kit, no GMS (zxing-core decodes).
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)

    testImplementation(libs.kotlin.test)
    // Robolectric + Compose UI tests are JUnit4; the vintage engine runs them under the
    // JUnit Platform that the existing kotlin.test (JUnit5) tests already use.
    testImplementation(libs.junit4)
    testImplementation(libs.robolectric)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
    testRuntimeOnly(libs.junit.jupiter.engine)
    testRuntimeOnly(libs.junit.vintage.engine)
    debugImplementation(platform(libs.compose.bom))
    debugImplementation(libs.compose.ui.test.manifest)

    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.kotlin.test) // the S3 E3 test (MeshE3Test) uses kotlin.test assertions
}

tasks.withType<Test> {
    useJUnitPlatform()
}

// The committed fixture is the single source of truth (§6); mirror it into
// assets at build time instead of committing a copy that can drift.
val syncFixtureAsset = tasks.register<Copy>("syncFixtureAsset") {
    from(rootProject.file("fixtures/catalogue.v1.json"))
    into(layout.projectDirectory.dir("src/main/assets"))
}

tasks.named("preBuild") {
    dependsOn(syncFixtureAsset)
}
