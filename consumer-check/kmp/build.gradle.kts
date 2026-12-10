plugins {
    alias(libs.plugins.kotlin.multiplatform)
    id("dev.edde746.strings")
}

val kitVersion: String by extra

kotlin {
    jvm()
    iosArm64()
    iosSimulatorArm64()
    macosArm64()
    tvosArm64()
    tvosSimulatorArm64()

    sourceSets {
        commonMain.dependencies { implementation("dev.edde746:trackers:$kitVersion") }
        commonTest.dependencies { implementation(kotlin("test")) }
    }
}

strings {
    sourceDir.set(layout.projectDirectory.dir("i18n"))
    packageName.set("com.example.strings")
    objectName.set("T")
    baseLocale.set("en")
}
