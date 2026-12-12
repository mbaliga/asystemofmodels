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

// The desktop node's testkit install (desktop/packaging/macos/macplatform/build/testkit/lib, or desktop/node/build/testkit/lib on Linux): every jar the launcher links against.
val testkitLib: String = (findProperty("testkitLib") as String?) ?: throw GradleException("pass -PtestkitLib=<the testkit lib directory>")

dependencies {
    compileOnly(fileTree(testkitLib) { include("*.jar") })
}

// The launcher jar is dropped into the testkit lib directory by the workflow (and by the Linux dry run) and started with `java -cp "<lib>/*" ... En0Launcher`.
tasks.jar { archiveFileName.set("apple-ci-lender.jar") }
