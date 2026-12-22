plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.ksp)
}

// S3 s3-android-wear: the Android half of the mesh. Everything the pure-JVM :core:mesh leaves to a platform lives here: the Keystore NIK and leaf,
// the platform-TLS context factory, the ConnectivityManager interface provider, the situation probe, the Room registry and the Room ledger sink.
// No GMS/Firebase/ML Kit, no discovery (OD-S3-3), no loopback listener, no test mode. The testkit (core/mesh testFixtures) is NEVER a dependency.
android {
    namespace = "xyz.mdhv.asom.mesh.android"
    compileSdk = 35

    defaultConfig {
        minSdk = 29
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        // Robolectric fetches its android-all runtime jars at test time; same Google-hosted Maven Central mirror as :app.
        unitTests.all {
            it.systemProperty("robolectric.dependency.repo.url", "https://maven-central.storage-download.googleapis.com/maven2")
            it.systemProperty("robolectric.dependency.repo.id", "google-maven-central-mirror")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    api(project(":core:contract"))
    api(project(":core:manifest"))
    api(project(":core:mesh"))
    api(project(":core:mesh-router"))
    // The Room ledger (fail-closed sink) and the Room registry.
    api(project(":ledger"))
    api(libs.room.runtime)
    ksp(libs.room.compiler)

    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.core)
    // QR encode (and decode, from the camera in :app): core only, no ML Kit, no GMS.
    api(libs.zxing.core)

    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit4)
    testImplementation(libs.robolectric)
    testRuntimeOnly(libs.junit.jupiter.engine)
    testRuntimeOnly(libs.junit.vintage.engine)

    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.kotlin.test)
    // E3 only: the W08 hostile-peer matrix runs in the guest, in the TEST APK. The test kit is never a dependency of main, :app or :wear.
    androidTestImplementation(testFixtures(project(":core:mesh")))
}

tasks.withType<Test> {
    useJUnitPlatform()
}
