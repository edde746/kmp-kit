pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

plugins {
    // Provisions the JDK toolchains a host lacks.
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "kit"

// Each library is a folder with its own build file; a folder without one is skipped.
listOf("desktop-platform", "trackers", "compose-focus", "strings-gradle-plugin")
    .filter { file("$it/build.gradle.kts").exists() }
    .forEach { include(":$it") }
