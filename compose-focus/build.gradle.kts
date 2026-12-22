import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// D-pad, remote and keyboard focus for Compose Multiplatform on Android and the desktop JVM.
plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kmp.library)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.maven.publish)
}

kotlin {
    explicitApi()
    jvmToolchain(25)

    android {
        namespace = "dev.edde746.focus"
        // Compose UI and Foundation 1.13, which this library's API exposes, require compileSdk 37.1 of their consumers
        // (their AARs' minCompileSdk); the library itself asks for nothing newer. It builds on 37.2.
        compileSdk { version = release(37) { minorApiLevel = 2 } }
        aarMetadata { minCompileSdk { version = release(37) { minorApiLevel = 1 } } }
        minSdk = 25
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
    }
    jvm {
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
    }

    sourceSets {
        commonMain.dependencies {
            api(libs.compose.runtime)
            api(libs.compose.foundation)
            api(libs.compose.ui)
        }
        jvmTest.dependencies {
            implementation(kotlin("test"))
            // The tests compose through Compose's UI test API, on this host's Skia build.
            implementation(libs.compose.ui.test)
            implementation(compose.desktop.currentOs)
        }
    }
}

mavenPublishing {
    pom {
        name = "compose-focus"
        description = "D-pad, remote and keyboard focus for Compose Multiplatform on Android and the desktop JVM."
    }
}
