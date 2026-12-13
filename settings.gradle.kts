rootProject.name = "hammurabi"

pluginManagement {
    repositories {
        mavenCentral()
        // Ktor's Gradle plugin (group `io.ktor.plugin`, marker and implementation) is not on Maven Central; the other plugins are.
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
    versionCatalogs {
        create("ktorLibs").from("io.ktor:ktor-version-catalog:3.6.2")
    }
}

include(":core")
include(":server")
