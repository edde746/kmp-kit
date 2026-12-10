package dev.edde746.strings

import com.android.build.api.variant.AndroidComponentsExtension
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.attributes.Attribute
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import org.jetbrains.kotlin.gradle.plugin.KotlinSourceSetContainer
import org.jetbrains.kotlin.gradle.plugin.KotlinTargetsContainer

/**
 * Generates Kotlin string accessors from a folder of `<locale>.i18n.json` files; error messages name each file by its
 * path from the build's root directory. The semantics are in [CatalogReader], the generated shape in [KotlinRenderer].
 *
 * ```
 * plugins { id("dev.edde746.strings") }
 * strings {
 *     sourceDir.set(layout.projectDirectory.dir("i18n"))
 *     packageName.set("com.example.strings")
 *     objectName.set("T")
 *     baseLocale.set("en")
 * }
 * ```
 * Its tasks:
 * - `generateStrings`, the accessors and the runtime they call ([GenerateStrings]). Its output is a source directory
 *   of `commonMain` with the Kotlin Multiplatform plugin, of `main` with the Kotlin JVM plugin, and of every variant of
 *   an Android app or library. Every task that compiles them depends on the generator.
 * - `generateInfoPlistStrings`, the Apple apps' localized Info.plist strings ([GenerateInfoPlistStrings]).
 * - `checkTranslations`, which fails on every base string a translation lacks ([CheckTranslations]).
 */
public class StringsPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        val ext = project.extensions.create("strings", StringsExtension::class.java)
        ext.locales.convention(emptyList())
        ext.infoPlistKeys.convention(emptyMap())
        ext.interpolation.convention(Interpolation.BRACES)
        ext.swiftNames.convention(false)
        val root = project.layout.settingsDirectory
        val sourceFiles = ext.sourceDir.map { dir -> project.fileTree(dir) { include("*$SOURCE_SUFFIX") } }
        project.tasks.withType(StringsTask::class.java).configureEach {
            sources.from(sourceFiles)
            displayRoot.set(root)
            baseLocale.set(ext.baseLocale)
            locales.set(ext.locales)
            interpolation.set(ext.interpolation)
            swiftNames.set(ext.swiftNames)
        }
        val generate = project.tasks.register("generateStrings", GenerateStrings::class.java) {
            group = "build"
            description = "Generates the Kotlin string accessors from the module's *.i18n.json."
            packageName.set(ext.packageName)
            objectName.set(ext.objectName)
            sourcePattern.set(ext.sourceDir.map { "${it.asFile.relativeToOrSelf(root.asFile).invariantSeparatorsPath}/*$SOURCE_SUFFIX" })
            outputDir.set(project.layout.buildDirectory.dir("generated/strings/kotlin"))
        }
        fun addSources(sourceSet: String) {
            (project.extensions.getByName("kotlin") as KotlinSourceSetContainer).sourceSets.named(sourceSet) { kotlin.srcDir(generate) }
        }
        project.pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") {
            addSources("commonMain")
            val targets = (project.extensions.getByName("kotlin") as KotlinTargetsContainer).targets
            ext.swiftNames.convention(project.provider { targets.any { it.attributes.getAttribute(KONAN_TARGET)?.substringBefore('_') in APPLE } })
        }
        project.pluginManager.withPlugin("org.jetbrains.kotlin.jvm") { addSources("main") }
        // An Android app or library compiles each variant's Kotlin sources, whichever Kotlin plugin it has.
        for (id in listOf("com.android.application", "com.android.library")) {
            project.pluginManager.withPlugin(id) {
                val components = project.extensions.getByType(AndroidComponentsExtension::class.java)
                components.onVariants(components.selector().all()) { variant ->
                    variant.sources.kotlin?.addGeneratedSourceDirectory(generate, GenerateStrings::outputDir)
                }
            }
        }
        // IDE sync resolves sources without compiling; have it generate them too.
        project.tasks.named { it == "prepareKotlinIdeaImport" }.configureEach { dependsOn(generate) }
        project.tasks.register("generateInfoPlistStrings", GenerateInfoPlistStrings::class.java) {
            group = "build"
            description = "Generates the Apple apps' <locale>.lproj/InfoPlist.strings from the module's *.i18n.json."
            keys.set(ext.infoPlistKeys)
            outputDir.set(project.layout.buildDirectory.dir("generated/strings/apple"))
        }
        project.tasks.register("checkTranslations", CheckTranslations::class.java) {
            group = "verification"
            description = "Fails on every string of the base locale that a translation lacks."
        }
    }

    private companion object {
        /** The Kotlin/Native target of a Kotlin target (`ios_arm64`), as Kotlin's Gradle plugin publishes it. */
        val KONAN_TARGET: Attribute<String> = Attribute.of("org.jetbrains.kotlin.native.target", String::class.java)

        /** The Kotlin/Native target families that export Objective-C headers to Swift. */
        val APPLE = setOf("ios", "macos", "tvos", "watchos")
    }
}

/** How a string writes its parameters. */
public enum class Interpolation {
    /** `${name}` is a parameter; every other character, `$` and `\` included, is literal text. */
    BRACES,

    /**
     * Slang's default (`dart`): `${name}` and `$name` are parameters (`$name` ends at the first character that isn't a
     * letter, digit or `_`); `\$` is a literal `$`, as is a `$` that no name follows (`$ 5`, `5$`). Any other backslash
     * fails, as slang would read it as a Dart string escape.
     */
    DART,
}

public abstract class StringsExtension {
    /** The folder of `<locale>.i18n.json` files. */
    public abstract val sourceDir: DirectoryProperty

    /**
     * The generated code's package: a package of its own per module, as the generated runtime (`Locales`,
     * `LocaleTable`, `PluralCategory`) is internal to the module.
     */
    public abstract val packageName: Property<String>

    /**
     * The object that holds every string, a Kotlin class name (`[A-Z][A-Za-z0-9_]*`) other than the standard library
     * classes the generated code names (`String`, `Int`, `List`, …): `T` gives `T.player.play`.
     */
    public abstract val objectName: Property<String>

    /** The locale that defines every key and its shape, and that every string falls back to: `en`. */
    public abstract val baseLocale: Property<String>

    /** The locales to read, by tag, the base among them. Empty, the default, reads every file in [sourceDir]. */
    public abstract val locales: ListProperty<String>

    /** How strings write parameters; [Interpolation.BRACES] by default. */
    public abstract val interpolation: Property<Interpolation>

    /**
     * Whether keys that are poor Swift names (Swift keywords, `NSObject` members: `copy`, `description`, `default`)
     * are read in Swift as `<key>Text` (`@ObjCName("copyText")`); a group then may not also hold that `<key>Text` key.
     * On by default when the Kotlin Multiplatform plugin has an Apple target, off otherwise.
     */
    public abstract val swiftNames: Property<Boolean>

    /** Info.plist key → the path of its string (`app.localNetworkUsage`), for `generateInfoPlistStrings`. */
    public abstract val infoPlistKeys: MapProperty<String, String>
}

/** A task that reads the string sources. */
@DisableCachingByDefault(because = "Each task says whether it caches")
public abstract class StringsTask : DefaultTask() {
    /** The `<tag>.i18n.json` files; the file name is the locale. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    public abstract val sources: ConfigurableFileCollection

    /** Error messages show source paths relative to this directory. */
    @get:Internal
    public abstract val displayRoot: DirectoryProperty

    @get:Input
    public abstract val baseLocale: Property<String>

    @get:Input
    public abstract val locales: ListProperty<String>

    @get:Input
    public abstract val interpolation: Property<Interpolation>

    @get:Input
    public abstract val swiftNames: Property<Boolean>

    internal fun catalog(): Catalog {
        val root = displayRoot.get().asFile
        val files = sources.files.map { StringsSource(it.relativeToOrSelf(root).invariantSeparatorsPath, it.name, it.readBytes()) }
        return try {
            CatalogReader.read(files, baseLocale.get(), locales.get(), interpolation.get(), swiftNames.get())
        } catch (e: StringsException) {
            throw GradleException("Invalid string sources:\n${e.message}")
        }
    }
}

@CacheableTask
public abstract class GenerateStrings : StringsTask() {
    @get:Input
    public abstract val packageName: Property<String>

    @get:Input
    public abstract val objectName: Property<String>

    /** The sources as the generated files' header names them. */
    @get:Input
    public abstract val sourcePattern: Property<String>

    @get:OutputDirectory
    public abstract val outputDir: DirectoryProperty

    @TaskAction
    public fun generate() {
        val renderer = KotlinRenderer(packageName.get(), objectName.get(), sourcePattern.get())
        val output = try {
            renderer.render(catalog())
        } catch (e: StringsException) {
            throw GradleException("Invalid string sources:\n${e.message}")
        }
        val dir = outputDir.get().asFile
        dir.deleteRecursively()
        for ((path, text) in output) dir.resolve(path).apply { parentFile.mkdirs() }.writeText(text)
    }
}

/**
 * Writes `<locale>.lproj/InfoPlist.strings` for every locale: the Info.plist keys whose text people read (a permission
 * prompt's purpose), from the strings [keys] names, in the base locale where a translation lacks one. No keys, no
 * files. Nothing copies them into an app: an Apple app's build adds the `<locale>.lproj` folders to its bundle's
 * resources (an Xcode build phase, or XcodeGen sources), where the system reads them; the Info.plist itself holds the
 * base text as the key's value.
 */
@CacheableTask
public abstract class GenerateInfoPlistStrings : StringsTask() {
    /** Info.plist key → the path of its string. */
    @get:Input
    public abstract val keys: MapProperty<String, String>

    @get:OutputDirectory
    public abstract val outputDir: DirectoryProperty

    @TaskAction
    public fun generate() {
        val dir = outputDir.get().asFile
        dir.deleteRecursively()
        val keys = keys.get()
        if (keys.isEmpty()) return
        for (key in keys.keys) {
            if (key.isEmpty() || !key.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it in "_.-" }) {
                throw GradleException("Info.plist key \"$key\" must be ASCII letters, digits, '_', '.' or '-'")
            }
        }
        val catalog = catalog()
        for (locale in catalog.locales) {
            val entries = keys.map { (plistKey, path) ->
                val text = text(locale.root, path) ?: text(catalog.base.root, path)
                    ?: throw GradleException("${catalog.base.source} has no string $path for the Info.plist's $plistKey")
                text.codePoints().filter { !isXmlCharacter(it) }.findFirst().ifPresent {
                    throw GradleException("${locale.source}: $path holds U+%04X, which an XML property list can't".format(it))
                }
                plistKey to text
            }
            dir.resolve("${locale.tag}.lproj/InfoPlist.strings").apply { parentFile.mkdirs() }.writeText(plist(entries))
        }
    }

    private fun text(group: Node.Group, path: String): String? {
        val node = path.split('.').fold<String, Node?>(group) { node, key -> (node as? Node.Group)?.children?.get(key) }
        val parts = (node as? Node.Text)?.template?.parts ?: return null
        if (parts.any { it is Template.Part.Param }) throw GradleException("$path: an Info.plist string takes no parameters")
        return parts.joinToString("") { (it as Template.Part.Literal).text }
    }

    /**
     * XML 1.0's characters: tab, line feed, carriage return and every code point from U+0020 on but U+FFFE, U+FFFF and
     * the surrogates (a surrogate pair is one code point; a lone surrogate isn't a character).
     */
    private fun isXmlCharacter(codePoint: Int) = codePoint == 0x9 || codePoint == 0xA || codePoint == 0xD ||
        codePoint in 0x20..0xD7FF || codePoint in 0xE000..0xFFFD || codePoint in 0x10000..0x10FFFF

    /** An XML property list: a `.strings` table may be one, as Xcode's own compiled tables are (binary ones). */
    private fun plist(entries: List<Pair<String, String>>): String = buildString {
        appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
        appendLine("""<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">""")
        appendLine("""<plist version="1.0">""")
        appendLine("<dict>")
        for ((key, value) in entries) {
            appendLine("\t<key>${xml(key)}</key>")
            appendLine("\t<string>${xml(value)}</string>")
        }
        appendLine("</dict>")
        appendLine("</plist>")
    }

    private fun xml(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}

/**
 * Fails, listing them per locale, on the base strings a translation lacks or leaves empty. Those show in the base
 * language at run time, so nothing else flags them. Nothing runs it unless a build asks: `./gradlew checkTranslations`,
 * or `tasks.named("check") { dependsOn("checkTranslations") }`.
 */
@DisableCachingByDefault(because = "It writes nothing")
public abstract class CheckTranslations : StringsTask() {
    @TaskAction
    public fun check() {
        val catalog = catalog()
        val missing = untranslated(catalog)
        if (missing.isEmpty()) return
        val report = missing.entries.joinToString("\n") { (tag, keys) -> "$tag$SOURCE_SUFFIX lacks ${keys.size}: ${keys.joinToString()}" }
        throw GradleException("Strings of ${catalog.base.tag}$SOURCE_SUFFIX that a translation lacks, which show untranslated there:\n$report")
    }
}

/** Per translation's tag, the paths of the base strings and plurals it doesn't have; translations that have them all are left out. */
internal fun untranslated(catalog: Catalog): Map<String, List<String>> = catalog.locales.drop(1)
    .associate { it.tag to untranslated(catalog.base.root, it.root, path = "") }
    .filterValues { it.isNotEmpty() }

private fun untranslated(base: Node.Group, translation: Node.Group?, path: String): List<String> =
    base.children.flatMap { (key, node) ->
        val keyPath = if (path.isEmpty()) key else "$path.$key"
        val translated = translation?.children?.get(key)
        when {
            node is Node.Group -> untranslated(node, translated as Node.Group?, keyPath)
            translated == null -> listOf(keyPath)
            else -> emptyList()
        }
    }
