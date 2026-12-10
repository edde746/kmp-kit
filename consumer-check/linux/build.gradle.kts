plugins {
    alias(libs.plugins.kotlin.jvm)
}

val kitVersion: String by extra

// desktop-platform's JDK.
kotlin { jvmToolchain(25) }

dependencies {
    // desktop-platform's linux feature and nothing else: the variant has to bring every dependency the code needs.
    implementation("dev.edde746:desktop-platform:$kitVersion") {
        capabilities { requireCapability("dev.edde746:desktop-platform-linux") }
    }
}

// `build` runs the probe as well.
val runConsumer = tasks.register<JavaExec>("runConsumer") {
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("consumer.linux.MainKt")
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(25)) })
}
tasks.named("build") { dependsOn(runConsumer) }
