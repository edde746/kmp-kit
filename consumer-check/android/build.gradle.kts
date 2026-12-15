plugins {
    alias(libs.plugins.android.application)
    id("dev.edde746.strings")
}

val kitVersion: String by extra

android {
    namespace = "consumer.android"
    // compose-focus's AAR requires 37.1 (Compose's own AARs do); trackers' requires 25. Both libraries' minSdk.
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        applicationId = "consumer.android"
        minSdk = 25
        targetSdk = 37
    }
}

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
