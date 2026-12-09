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
    api(libs.kotlinx.serialization.json)
    testImplementation(libs.kotlin.test)
}

tasks.test {
    useJUnitPlatform()
}

// S2: the compiled-in starter catalogue (OD-17). Copied from the repo-level fixture, resolved relative
// to projectDir so the mapped desktop / ubuntu-touch / engine builds that include this module work too.
tasks.processResources {
    from(file("$projectDir/../../fixtures/catalogue.starter.v1.json")) {
        into("xyz/mdhv/asom/catalogue")
    }
}
