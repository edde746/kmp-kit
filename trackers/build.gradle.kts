// Clients for the Trakt, Simkl, MyAnimeList, AniList and MDBList APIs: sign-in (device code, or an OAuth relay's
// result), watched history and scrobbles, ratings, and the lists the services offer, over Ktor. The app passes in its
// client registrations, a token source and a logger; the library stores nothing.
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kmp.library)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.maven.publish)
}

kotlin {
    explicitApi()
    jvmToolchain(27)

    android {
        namespace = "dev.edde746.trackers"
        compileSdk = 37
        minSdk = 25
        // The module uses no Android API: an app compiling against any SDK from its minSdk on can take it.
        aarMetadata { minCompileSdk = 25 }
        withHostTest {}
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
    }

    jvm {
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
    }

    iosArm64()
    iosSimulatorArm64()
    macosArm64()
    macosX64()
    tvosArm64()
    tvosSimulatorArm64()

    sourceSets {
        commonMain.dependencies {
            api(libs.kotlinx.coroutines.core)
            api(libs.kotlinx.serialization.json)
            api(libs.ktor.client.core)
            implementation(libs.kotlinx.io.core)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.ktor.client.mock)
        }
    }
}

mavenPublishing {
    pom {
        name = "trackers"
        description = "Trakt, Simkl, MyAnimeList, AniList and MDBList API clients for Kotlin Multiplatform."
    }
}
