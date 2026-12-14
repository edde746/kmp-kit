// Touch for Compose Multiplatform's desktop panels on JetBrains Runtime's Wayland toolkit, read from the toolkit's
// Wayland connection over the JDK's FFM API (libwayland-client). JDK 25, as desktop-platform; the app runs with
// --enable-native-access=ALL-UNNAMED and the toolkit's --add-exports.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.maven.publish)
}

kotlin {
    jvmToolchain(25)
    explicitApi()
}

dependencies {
    // DesktopLog, the kit's log; ComposePanel, which the API takes.
    api(project(":desktop-platform"))
    api(libs.compose.ui)
    testImplementation(kotlin("test-junit"))
    // Taps through a Compose scene with Foundation's clickables, on this host's Skia build.
    testImplementation(libs.compose.foundation)
    testImplementation(compose.desktop.currentOs)
}

mavenPublishing {
    pom {
        name = "wayland-touch"
        description = "Touch for Compose Multiplatform's desktop panels on JetBrains Runtime's Wayland toolkit."
    }
}
