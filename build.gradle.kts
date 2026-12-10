import com.vanniktech.maven.publish.DeploymentValidation
import com.vanniktech.maven.publish.MavenPublishBaseExtension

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
// ~/.m2; `./gradlew publishToMavenCentral` uploads, signs and releases them, with the credentials and the signing key
// in ORG_GRADLE_PROJECT_mavenCentralUsername, ..._mavenCentralPassword, ..._signingInMemoryKey and
// ..._signingInMemoryKeyPassword (the publish workflow sets them from the repository's secrets). Each library names
// and describes itself in its own build file.
subprojects {
    group = "dev.edde746"
    version = providers.gradleProperty("kit.version").get()
    plugins.withId("com.vanniktech.maven.publish") {
        extensions.configure<MavenPublishBaseExtension> {
            publishToMavenCentral(automaticRelease = true, validateDeployment = DeploymentValidation.PUBLISHED)
            // Central needs every file signed; without a key (publishToMavenLocal, a local build) nothing is.
            if (providers.gradleProperty("signingInMemoryKey").isPresent) {
                signAllPublications()
            }
            pom {
                url = "https://github.com/edde746/kmp-kit"
                inceptionYear = "2026"
                licenses {
                    license {
                        name = "GNU General Public License v3.0"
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
    }
}
