// A consumer of the libraries as published, before a release: every dev.edde746 module and the strings plugin come
// from the Maven repository -PkitRepo names (`./gradlew publishToMavenLocal -Dmaven.repo.local=<it>` fills it), the
// rest from Maven Central and Google. `../gradlew -p consumer-check build -PkitRepo=<it>` compiles, tests and runs:
// - jvm: a desktop JVM app on desktop-platform (without its linux feature), trackers and compose-focus, with one strings
//   locale and plurals;
// - linux: desktop-platform's linux feature alone, its Linux secret store and media controls made at run time;
// - kmp: a Kotlin Multiplatform library in strict explicit API mode on trackers for the JVM and every Apple target
//   (macOS only), with two locales;
// - android: an Android app on trackers and compose-focus (AGP's AAR metadata check), with Android's built-in Kotlin.
pluginManagement {
    val kitRepo = providers.gradleProperty("kitRepo").get()
    val kitVersion = java.util.Properties().apply { file("../gradle.properties").inputStream().use { load(it) } }.getProperty("kit.version")
    repositories {
        exclusiveContent {
            forRepository { maven { url = uri(kitRepo) } }
            filter {
                includeGroup("dev.edde746")
                includeGroup("dev.edde746.strings")
            }
        }
        google()
        mavenCentral()
        gradlePluginPortal()
    }
    plugins { id("dev.edde746.strings") version kitVersion }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositories {
        exclusiveContent {
            forRepository { maven { url = uri(providers.gradleProperty("kitRepo").get()) } }
            filter { includeGroup("dev.edde746") }
        }
        google()
        mavenCentral()
    }
    // The kit's own versions: Kotlin, AGP and the libraries' dependencies.
    versionCatalogs { create("libs") { from(files("../gradle/libs.versions.toml")) } }
}

val kitVersion: String = java.util.Properties().apply { file("../gradle.properties").inputStream().use { load(it) } }.getProperty("kit.version")
gradle.beforeProject { extensions.extraProperties["kitVersion"] = kitVersion }

rootProject.name = "kmp-kit-consumer"
include(":jvm", ":linux", ":kmp", ":android")
