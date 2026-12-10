plugins {
    alias(libs.plugins.kotlin.multiplatform)
    id("dev.edde746.strings")
}

val kitVersion: String by extra

kotlin {
    // A library's strict API mode: the generated accessors state their visibility and types.
    explicitApi()
    jvm()
    iosArm64()
    iosSimulatorArm64()
    macosArm64()
    macosX64()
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

// An arm64 Mac can't run the macosX64 tests, but `build` still links them against trackers' macosX64 klib.
tasks.named("build") { dependsOn("linkDebugTestMacosX64") }
