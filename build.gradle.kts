plugins {
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.compose.multiplatform) apply false
    alias(libs.plugins.android.kmp.library) apply false
}

// Every library publishes under one group and the kit's version. `./gradlew publishAllPublicationsToDraftRepository`
// writes them to the draft Maven repository beside this checkout (../maven), which the apps' draft branches read.
subprojects {
    group = "com.edde746"
    version = providers.gradleProperty("kit.version").get()
    plugins.withId("maven-publish") {
        extensions.configure<PublishingExtension> {
            repositories {
                maven {
                    name = "draft"
                    url = uri(rootDir.resolve("../maven"))
                }
            }
        }
    }
}
