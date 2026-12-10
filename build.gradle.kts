import com.vanniktech.maven.publish.MavenPublishBaseExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinProjectExtension
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile

plugins {
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.compose.multiplatform) apply false
    alias(libs.plugins.android.kmp.library) apply false
    alias(libs.plugins.maven.publish) apply false
    alias(libs.plugins.dokka) apply false
}

// Every library publishes as dev.edde746:<its folder>:<kit.version>. `./gradlew publishToMavenLocal` installs them in
// the local Maven repository; `./gradlew publishToMavenCentral` signs them and uploads them as one user-managed Central
// Portal deployment, logging its id, and ends there: the plugin waits for Central's validation only on its automatic
// release path, so nothing here waits for it. The deployment goes public with the Portal's Publish button once the
// Portal shows it VALIDATED (README.md, Releases); the plugin's `publishAndReleaseToMavenCentral` would skip that
// review and release at once, and nothing runs it. The credentials and the signing key come from
// ORG_GRADLE_PROJECT_mavenCentralUsername, ..._mavenCentralPassword, ..._signingInMemoryKey and
// ..._signingInMemoryKeyPassword (the publish workflow sets them from the `release` environment's secrets). Each
// library names and describes itself in its own build file.
//
// The conventions every library shares:
// - each archive (jars, sources and javadoc jars, AARs, klibs) holds the licence and the notice in
//   META-INF/licenses/<library>/;
// - the javadoc jar is Dokka's HTML;
// - the public ABI is checked against the library's committed dump (api/) by `check`; `./gradlew updateKotlinAbi`
//   rewrites the dumps after a deliberate API change;
// - JVM bytecode is compiled against the class library of its target JDK (-Xjdk-release), not the toolchain's.
val licenceFiles = files("LICENSE", "NOTICE")

subprojects {
    group = "dev.edde746"
    version = providers.gradleProperty("kit.version").get()

    val licences = "META-INF/licenses/${project.name}"
    plugins.withId("com.vanniktech.maven.publish") {
        apply(plugin = "org.jetbrains.dokka")
        extensions.configure<MavenPublishBaseExtension> {
            publishToMavenCentral(automaticRelease = false)
            // Central needs every file signed; without a key (publishToMavenLocal, a local build) nothing is.
            if (providers.gradleProperty("signingInMemoryKey").isPresent) {
                signAllPublications()
            }
            pom {
                url = "https://github.com/edde746/kmp-kit"
                inceptionYear = "2026"
                licenses {
                    license {
                        name = "GPL-3.0-only"
                        url = "https://www.gnu.org/licenses/gpl-3.0.txt"
                        distribution = "repo"
                    }
                }
                developers {
                    developer {
                        id = "edde746"
                        name = "edde746"
                        url = "https://github.com/edde746"
                    }
                }
                scm {
                    url = "https://github.com/edde746/kmp-kit"
                    connection = "scm:git:https://github.com/edde746/kmp-kit.git"
                    developerConnection = "scm:git:ssh://git@github.com/edde746/kmp-kit.git"
                }
            }
        }
        tasks.withType<AbstractArchiveTask>().configureEach {
            from(licenceFiles) { into(licences) }
        }
    }

    for (kotlin in listOf("org.jetbrains.kotlin.multiplatform", "org.jetbrains.kotlin.jvm")) {
        pluginManager.withPlugin(kotlin) {
            extensions.configure<KotlinProjectExtension> {
                @OptIn(ExperimentalAbiValidation::class)
                abiValidation {
                    tasks.named("check") { dependsOn(checkTaskProvider) }
                }
            }
        }
    }

    // Android's compilations compile against android.jar, which has no JDK release to select.
    tasks.withType<KotlinJvmCompile>().configureEach {
        if (!name.contains("Android")) {
            compilerOptions.freeCompilerArgs.addAll(compilerOptions.jvmTarget.map { listOf("-Xjdk-release=${it.target}") })
        }
    }
}
