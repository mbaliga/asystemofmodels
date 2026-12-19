// :engine:jni (engine/jni): the pure-JVM Kotlin binding over the asom_engine native library. No android.* imports,
// Android-compatible APIs only. Project paths are the ROOT paths (mapped by directory in each consuming settings file).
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
    api(project(":core:inference-api"))
    api(project(":core:catalogue"))
    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlinx.coroutines.test)
}

// The plain `test` task never needs the native library (loader decisions, RAM guard, templates, queue, defaults).
tasks.test {
    useJUnitPlatform()
}
