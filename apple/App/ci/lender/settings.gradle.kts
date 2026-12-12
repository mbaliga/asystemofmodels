// apple/App/ci/lender: a SEPARATE Gradle build (it never evaluates ../../../../settings.gradle.kts and joins no other build). It compiles one test-only class, En0Launcher,
// against the jars of a desktop testkit install passed as -PtestkitLib=<dir>. Nothing here is shipped, and no jar of it is ever put in a package.
pluginManagement {
    repositories {
        maven("https://maven-central.storage-download.googleapis.com/maven2/") // Google-hosted Maven Central mirror first (hosted CI hit HTTP 429 from repo.maven.apache.org)
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
    }
    versionCatalogs {
        create("libs") { from(files("../../../../gradle/libs.versions.toml")) }
    }
}

rootProject.name = "asom-apple-ci-lender"
