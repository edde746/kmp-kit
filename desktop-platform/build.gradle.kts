// Windows and Linux system services for JVM desktop apps, over the JDK's FFM API (Win32, COM and the Windows Runtime,
// libsecret) and D-Bus (dbus-java). JDK 25; the app runs with --enable-native-access=ALL-UNNAMED.
//
// dbus-java is the feature variant `linux` (capability dev.edde746:desktop-platform-linux): the media controls (MPRIS),
// the screen saver inhibition and the file chooser portal need it on Linux, and a Windows build ships without it. The
// POM lists it as optional, with its version.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.maven.publish)
}

kotlin {
    jvmToolchain(25)
    explicitApi()
}

java {
    registerFeature("linux") {
        usingSourceSet(sourceSets["main"])
    }
}

// The feature's variants stand alone: a consumer asking for its capability gets the base module's dependencies too.
configurations {
    named("linuxApi") { extendsFrom(configurations.api.get()) }
    named("linuxImplementation") { extendsFrom(configurations.implementation.get()) }
    named("linuxRuntimeOnly") { extendsFrom(configurations.runtimeOnly.get()) }
}

val dbusJava = libs.versions.dbus.java.get()

dependencies {
    api(libs.kotlinx.coroutines.core)
    "linuxImplementation"(libs.dbus.java.core)
    "linuxRuntimeOnly"("com.github.hypfvieh:dbus-java-transport-native-unixsocket:$dbusJava")
    testImplementation(kotlin("test-junit"))
    testImplementation(libs.dbus.java.core)
    testImplementation("com.github.hypfvieh:dbus-java-transport-native-unixsocket:$dbusJava")
    testImplementation(libs.kotlinx.serialization.json)
}

// DesktopWindow reaches the native windows through AWT's internals, as an app's JVM flags let it.
tasks.test {
    val os = System.getProperty("os.name")
    jvmArgs("--enable-native-access=ALL-UNNAMED", "--add-exports=java.desktop/sun.awt=ALL-UNNAMED")
    if (os.startsWith("Windows")) jvmArgs("--add-exports=java.desktop/sun.awt.windows=ALL-UNNAMED")
    if (os.startsWith("Linux")) jvmArgs("--add-opens=java.desktop/sun.awt.X11=ALL-UNNAMED")
}

mavenPublishing {
    pom {
        name = "desktop-platform"
        description = "Windows and Linux system services for JVM desktop apps over the JDK's FFM API and D-Bus."
    }
}
