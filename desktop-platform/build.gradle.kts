// Windows and Linux system services for JVM desktop apps, over the JDK's FFM API (Win32, COM and the Windows Runtime,
// libsecret) and D-Bus (dbus-java). JDK 25; the app runs with --enable-native-access=ALL-UNNAMED.
//
// dbus-java is compileOnly: an app adds dbus-java-core and dbus-java-transport-native-unixsocket to its Linux runtime
// for the media controls (MPRIS), the screen saver inhibition and the file chooser portal; a Windows build ships
// without them.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.maven.publish)
}

kotlin { jvmToolchain(25) }

dependencies {
    api(libs.kotlinx.coroutines.core)
    compileOnly(libs.dbus.java.core)
    testImplementation(kotlin("test-junit"))
    testImplementation(libs.dbus.java.core)
    testImplementation(libs.kotlinx.serialization.json)
}

tasks.test { jvmArgs("--enable-native-access=ALL-UNNAMED") }

mavenPublishing {
    pom {
        name = "desktop-platform"
        description = "Windows and Linux system services for JVM desktop apps over the JDK's FFM API and D-Bus."
    }
}
