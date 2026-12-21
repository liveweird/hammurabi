rootProject.name = "hammurabi"

pluginManagement {
    repositories {
        // Google's mirror of Maven Central, asked first: Central answers 429 to the addresses GitHub's runners share, and waiting inside
        // the job never cleared it (`.claude/docs/ci.md` "Transient resolution failures"). What the mirror lacks (a 404) comes from
        // Central below. Every file from either is checked against gradle/verification-metadata.xml. The URL is repeated further down
        // because Gradle evaluates this block on its own; keep the two equal.
        maven("https://maven-central.storage-download.googleapis.com/maven2/") { name = "MavenCentralMirror" }
        mavenCentral()
        // Ktor's Gradle plugin (group `io.ktor.plugin`, marker and implementation) is not on Maven Central; the other plugins are.
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        maven("https://maven-central.storage-download.googleapis.com/maven2/") { name = "MavenCentralMirror" }
        mavenCentral()
    }
    versionCatalogs {
        create("ktorLibs").from("io.ktor:ktor-version-catalog:3.6.2")
    }
}

include(":core")
include(":server")
