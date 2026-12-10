package com.edde746.strings

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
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

/**
 * Generates Kotlin string accessors from a folder of `<locale>.i18n.json` files; error messages name each file by its
 * path from the build's root directory. The semantics are in [CatalogReader], the generated shape in [KotlinRenderer].
 *
 * ```
 * plugins { id("com.edde746.strings") }
 * strings {
 *     sourceDir.set(layout.projectDirectory.dir("i18n"))
 *     packageName.set("com.example.strings")
 *     objectName.set("T")
 *     baseLocale.set("en")
 * }
 * kotlin { sourceSets { commonMain { kotlin.srcDir(tasks.named("generateStrings")) } } }
 * ```
 * Its tasks:
 * - `generateStrings`, the accessors ([GenerateStrings]). Added as a source directory, its output makes every task that
 *   compiles it depend on the generator.
 * - `generateInfoPlistStrings`, the Apple apps' localized Info.plist strings ([GenerateInfoPlistStrings]).
 * - `checkTranslations`, which fails on every base string a translation lacks ([CheckTranslations]).
 */
class StringsPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        val ext = project.extensions.create("strings", StringsExtension::class.java)
        ext.locales.convention(emptyList())
        ext.infoPlistKeys.convention(emptyMap())
        val root = project.layout.settingsDirectory
        val sourceFiles = ext.sourceDir.map { dir -> project.fileTree(dir) { include("*$SOURCE_SUFFIX") } }
        project.tasks.withType(StringsTask::class.java).configureEach {
            sources.from(sourceFiles)
            displayRoot.set(root)
            baseLocale.set(ext.baseLocale)
            locales.set(ext.locales)
        }
        val generate = project.tasks.register("generateStrings", GenerateStrings::class.java) {
            group = "build"
            description = "Generates the Kotlin string accessors from the module's *.i18n.json."
            packageName.set(ext.packageName)
            objectName.set(ext.objectName)
            sourcePattern.set(ext.sourceDir.map { "${it.asFile.relativeToOrSelf(root.asFile).invariantSeparatorsPath}/*$SOURCE_SUFFIX" })
            outputDir.set(project.layout.buildDirectory.dir("generated/strings/commonMain/kotlin"))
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
}

abstract class StringsExtension {
    /** The folder of `<locale>.i18n.json` files. */
    abstract val sourceDir: DirectoryProperty

    /** The generated code's package. The runtime it calls (`LocaleTable`, `PluralCategory`) is in this package too. */
    abstract val packageName: Property<String>

    /** The object that holds every string: `T` gives `T.player.play`. */
    abstract val objectName: Property<String>

    /** The locale that defines every key and its shape, and that every string falls back to: `en`. */
    abstract val baseLocale: Property<String>

    /** The locales to read, by tag, the base among them. Empty, the default, reads every file in [sourceDir]. */
    abstract val locales: ListProperty<String>

    /** Info.plist key → the path of its string (`app.localNetworkUsage`), for `generateInfoPlistStrings`. */
    abstract val infoPlistKeys: MapProperty<String, String>
}

/** A task that reads the string sources. */
@DisableCachingByDefault(because = "Each task says whether it caches")
abstract class StringsTask : DefaultTask() {
    /** The `<tag>.i18n.json` files; the file name is the locale. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val sources: ConfigurableFileCollection

    /** Error messages show source paths relative to this directory. */
    @get:Internal
    abstract val displayRoot: DirectoryProperty

    @get:Input
    abstract val baseLocale: Property<String>

    @get:Input
    abstract val locales: ListProperty<String>

    internal fun catalog(): Catalog {
        val root = displayRoot.get().asFile
        val files = sources.files.map { StringsSource(it.relativeToOrSelf(root).invariantSeparatorsPath, it.name, it.readBytes()) }
        return try {
            CatalogReader.read(files, baseLocale.get(), locales.get())
        } catch (e: StringsException) {
            throw GradleException("Invalid string sources:\n${e.message}")
        }
    }
}

@CacheableTask
abstract class GenerateStrings : StringsTask() {
    @get:Input
    abstract val packageName: Property<String>

    @get:Input
    abstract val objectName: Property<String>

    /** The sources as the generated files' header names them. */
    @get:Input
    abstract val sourcePattern: Property<String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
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
 * prompt's purpose), from the strings [keys] names, in the base locale where a translation lacks one. An Apple app's
 * build copies the folders into its bundle, where the system reads them; the Info.plist itself holds the base text,
 * as the key's base value. No keys, no files.
 */
@CacheableTask
abstract class GenerateInfoPlistStrings : StringsTask() {
    /** Info.plist key → the path of its string. */
    @get:Input
    abstract val keys: MapProperty<String, String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val dir = outputDir.get().asFile
        dir.deleteRecursively()
        val keys = keys.get()
        if (keys.isEmpty()) return
        val catalog = catalog()
        for (locale in catalog.locales) {
            val entries = keys.map { (plistKey, path) ->
                plistKey to (text(locale.root, path) ?: text(catalog.base.root, path)
                    ?: throw GradleException("${catalog.base.source} has no string $path for the Info.plist's $plistKey"))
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

    /** An XML property list: a `.strings` table may be one, as Xcode's own compiled tables are (binary ones). */
    private fun plist(entries: List<Pair<String, String>>): String = buildString {
        appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
        appendLine("""<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">""")
        appendLine("""<plist version="1.0">""")
        appendLine("<dict>")
        for ((key, value) in entries) {
            appendLine("\t<key>$key</key>")
            appendLine("\t<string>${value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")}</string>")
        }
        appendLine("</dict>")
        appendLine("</plist>")
    }
}

/**
 * Fails, listing them per locale, on the base strings a translation lacks or leaves empty. Those show in the base
 * language at run time, so nothing else flags them.
 */
@DisableCachingByDefault(because = "It writes nothing")
abstract class CheckTranslations : StringsTask() {
    @TaskAction
    fun check() {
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
