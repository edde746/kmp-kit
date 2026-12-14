import com.vanniktech.maven.publish.JavadocJar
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
}

// Every library publishes as dev.edde746:<its folder>:<kit.version>. `./gradlew publishToMavenLocal` installs them in
// the local Maven repository; `./gradlew publishAllPublicationsToPagesRepository -PpagesRepo=<folder>` publishes them
// into the Maven repository at <folder>, a checkout of edde746/maven (served at https://edde746.github.io/maven/),
// adding the version to each library's maven-metadata.xml there. The publish workflow does that for a release, signed
// with the key ORG_GRADLE_PROJECT_signingInMemoryKey and ..._signingInMemoryKeyPassword hold (from the `release`
// environment's secrets). Each library names and describes itself in its own build file.
//
// The conventions every library shares:
// - each archive (jars, sources jars, AARs, klibs) holds the licence and the notice in META-INF/licenses/<library>/;
// - no javadoc jars: only Maven Central asks for them;
// - the public ABI is checked against the library's committed dump (api/) by `check`; `./gradlew updateKotlinAbi`
//   rewrites the dumps after a deliberate API change;
// - JVM bytecode is compiled against the class library of its target JDK (-Xjdk-release), not the toolchain's.
val licenceFiles = files("LICENSE", "NOTICE")

subprojects {
    group = "dev.edde746"
    version = providers.gradleProperty("kit.version").get()

    val licences = "META-INF/licenses/${project.name}"
    plugins.withId("com.vanniktech.maven.publish") {
        extensions.configure<MavenPublishBaseExtension> {
            // The module's own plugins are applied before this one, so the plugin picks its platform from them now.
            configureBasedOnAppliedPlugins(javadocJar = JavadocJar.None())
            // A release signs every file; without a key (publishToMavenLocal, a local build) nothing is.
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
        providers.gradleProperty("pagesRepo").orNull?.let { pagesRepo ->
            extensions.configure<PublishingExtension> {
                repositories {
                    maven {
                        name = "pages"
                        url = uri(pagesRepo)
                    }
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
