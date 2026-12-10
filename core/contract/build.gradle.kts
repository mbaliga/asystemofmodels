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
    api(libs.kotlinx.serialization.json)
    // Flow appears in the §10A InferenceClient surface.
    api(libs.kotlinx.coroutines.core)
    testImplementation(libs.kotlin.test)
}

tasks.test {
    useJUnitPlatform()
}

tasks.test {
    // S3: the W00/W01/W01b vectors are read in place from lab/conformance (a separate build; nothing here depends on it).
    systemProperty("asom.conformanceDir", projectDir.resolve("../../lab/conformance").canonicalPath)
}
