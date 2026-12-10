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
    jvmToolchain(27)

    android {
        namespace = "com.edde746.focus"
        compileSdk = 37
        minSdk = 26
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
