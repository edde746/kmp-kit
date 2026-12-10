plugins {
    alias(libs.plugins.android.application)
    id("dev.edde746.strings")
}

val kitVersion: String by extra

android {
    namespace = "consumer.android"
    // compose-focus's AAR requires 37 (Compose's own AARs do); trackers' requires 26.
    compileSdk = 37
    defaultConfig {
        applicationId = "consumer.android"
        minSdk = 26
        targetSdk = 37
    }
}

kotlin { jvmToolchain(17) }

dependencies {
    implementation("dev.edde746:trackers:$kitVersion")
    implementation("dev.edde746:compose-focus:$kitVersion")
}

strings {
    sourceDir.set(layout.projectDirectory.dir("i18n"))
    packageName.set("consumer.android.strings")
    objectName.set("T")
    baseLocale.set("en")
}
