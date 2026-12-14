plugins {
    alias(libs.plugins.kotlin.jvm)
    id("dev.edde746.strings")
}

val kitVersion: String by extra

// desktop-platform's JDK.
kotlin { jvmToolchain(25) }

dependencies {
    // The linux feature, as a Linux build depends on it: dbus-java comes along.
    implementation("dev.edde746:desktop-platform:$kitVersion") {
        capabilities { requireCapability("dev.edde746:desktop-platform-linux") }
    }
    implementation("dev.edde746:wayland-touch:$kitVersion")
    implementation("dev.edde746:trackers:$kitVersion")
    implementation("dev.edde746:compose-focus:$kitVersion")
}

strings {
    sourceDir.set(layout.projectDirectory.dir("i18n"))
    packageName.set("consumer.jvm.strings")
    objectName.set("T")
    baseLocale.set("en")
}

// `build` runs the app as well: it fails on a wrong string.
val runConsumer = tasks.register<JavaExec>("runConsumer") {
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("consumer.jvm.MainKt")
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(25)) })
}
tasks.named("build") { dependsOn(runConsumer) }
