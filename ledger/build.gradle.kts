plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.ksp)
}

android {
    namespace = "xyz.mdhv.asom.ledger"
    compileSdk = 35

    defaultConfig {
        minSdk = 29
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        // Same Google-hosted Maven Central mirror as :app for Robolectric's android-all jars.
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
    implementation(project(":core:contract"))
    implementation(libs.androidx.core.ktx)
    // Runtime JsonElement DSL only (no serialization compiler plugin) — the
    // §9 export payload must be escaped correctly, not hand-rolled.
    implementation(libs.kotlinx.serialization.json)
    // api: LedgerDatabase (extends RoomDatabase) and Flow-returning DAOs are
    // part of this module's public surface consumed by :app.
    api(libs.room.runtime)
    api(libs.room.ktx)
    api(libs.androidx.work.runtime.ktx) // VerbosePurgeWorker.schedule/cancel in the public surface
    ksp(libs.room.compiler)
    testImplementation(libs.kotlin.test)
    // The migration test opens a real SQLite database under Robolectric (JUnit4, run by the vintage engine).
    testImplementation(libs.junit4)
    testImplementation(libs.robolectric)
    testRuntimeOnly(libs.junit.jupiter.engine)
    testRuntimeOnly(libs.junit.vintage.engine)
}

tasks.withType<Test> {
    useJUnitPlatform()
}
