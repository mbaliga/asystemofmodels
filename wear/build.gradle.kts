plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "xyz.mdhv.asom.wear"
    compileSdk = 35

    defaultConfig {
        // Wear convention: a standalone watch APK shares the phone app's application id
        // (it is a separate APK, not a rename of the package namespace).
        applicationId = "xyz.mdhv.asom"
        minSdk = 30
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        // Build identity shown on the About screen; local builds say "dev".
        buildConfigField("String", "BUILD_SHA", "\"${System.getenv("GITHUB_SHA")?.take(12) ?: "dev"}\"")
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
    implementation(project(":core:inference-api"))
    implementation(project(":storage"))
    implementation(project(":ledger"))
    // S3: the watch is a mesh REQUESTER only (it never lends and holds no cloud key). It depends on the Android mesh host layer and the router, NOT on :server.
    implementation(project(":mesh-android"))
    implementation(project(":core:mesh"))
    implementation(project(":core:mesh-router"))
    implementation(project(":core:manifest"))
    // S2: the llama.cpp binding (pure JVM, no NDK). The native AAR is opt-in (-Pasom.engine.native=true).
    implementation(project(":engine:jni"))
    if (findProject(":engine:android") != null) implementation(project(":engine:android"))

    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    // Wear Compose, Material 2 flavour. wear compose-material3 (1.5+) is stable but pulls
    // Compose 1.8, beyond the pinned BOM 2025.01.00 / AGP 8.7.3 toolchain, so 1.4.1 is used.
    implementation(libs.wear.compose.material)
    implementation(libs.wear.compose.foundation)
    implementation(libs.wear.compose.navigation)

    testImplementation(libs.kotlin.test)
    // Robolectric + Compose UI tests are JUnit4; the vintage engine runs them under the
    // JUnit Platform that the kotlin.test (JUnit5) tests use.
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
    androidTestImplementation(libs.kotlin.test) // the S3 E3 test (WearMeshE3Test) uses kotlin.test assertions
}

tasks.withType<Test> {
    useJUnitPlatform()
}
