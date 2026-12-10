import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
    `java-gradle-plugin`
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.sam.with.receiver)
    alias(libs.plugins.maven.publish)
}

// Gradle's Action lambdas take their argument as the receiver, as in build scripts.
samWithReceiver { annotation("org.gradle.api.HasImplicitReceiver") }

// The oldest JVM Gradle 9 runs on.
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin {
    explicitApi()
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
        // A plugin runs on the Kotlin standard library Gradle embeds, and build scripts read its classes with Gradle's
        // Kotlin compiler: the language and API of the oldest Gradle supported, 9.0 (Kotlin 2.2).
        languageVersion = KotlinVersion.KOTLIN_2_2
        apiVersion = KotlinVersion.KOTLIN_2_2
    }
}

gradlePlugin {
    plugins {
        register("strings") {
            id = "dev.edde746.strings"
            implementationClass = "com.edde746.strings.StringsPlugin"
            displayName = "Strings"
            description = "Kotlin string accessors with CLDR plurals from <locale>.i18n.json files."
        }
    }
}

mavenPublishing {
    pom {
        name = "strings-gradle-plugin"
        description = "Gradle plugin that generates Kotlin string accessors with CLDR plurals from <locale>.i18n.json files."
    }
}

// What the generated code compiles against in GeneratedCodeTest: the standard library at the compiler's version.
val stringsLibraries = configurations.dependencyScope("stringsLibraries")
val stringsClasspath = configurations.resolvable("stringsClasspath") {
    extendsFrom(stringsLibraries.get())
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
        attribute(TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE, objects.named(TargetJvmEnvironment.STANDARD_JVM))
    }
}

dependencies {
    compileOnly(libs.kotlin.gradle.plugin.api)
    compileOnly(libs.android.gradle.api)
    testImplementation(kotlin("test"))
    // The codegen tests compile what the generator emits and call it.
    testImplementation(libs.kotlin.compiler.embeddable)
    "stringsLibraries"(kotlin("stdlib"))
}

tasks.test {
    useJUnitPlatform()
    val classpath = files(stringsClasspath)
    inputs.files(classpath).withPropertyName("stringsClasspath").withNormalizer(ClasspathNormalizer::class.java)
    jvmArgumentProviders += CommandLineArgumentProvider { listOf("-Dstrings.classpath=${classpath.asPath}") }
}
