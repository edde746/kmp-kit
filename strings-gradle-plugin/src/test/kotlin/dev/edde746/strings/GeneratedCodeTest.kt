package dev.edde746.strings

import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.common.messages.MessageRenderer
import org.jetbrains.kotlin.cli.common.messages.PrintingMessageCollector
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.jetbrains.kotlin.config.Services
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.net.URLClassLoader
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Generates code from fixture catalogs, compiles what the generator writes and nothing else (`-Werror`, so the output
 * is also warning-free, and strict explicit API, as in a library) on the standard library alone and calls it, so
 * escaping, signatures, fallback and the CLDR plural rules are checked as behavior rather than as text.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GeneratedCodeTest {
    private val d = '$'
    private val sources = mapOf(
        "en" to """
            {
              "title": "Top level",
              "escaping": {
                "dollar": "Costs ${d}5, ${d}name and ${d}{amount}${d}",
                "quotes": "Say \"hi\" \\ back\\slash \\n \\u0041 \\${d}",
                "controls": "tab\there\nnew\r\u0001\u00ad\u2028end",
                "comment": "a /* b */ c */ /*",
                "unicode": "Łódź … 😀 \ud800",
                "adjacent": "${d}{a}${d}{b}text${d}{a}"
              },
              "order": "${d}{second} then ${d}{first} then ${d}{second}",
              "count": { "one": "${d}{label}: ${d}{n} item", "other": "${d}{label}: ${d}{n} items for ${d}{who}" },
              "only": { "other": "${d}{n} things" },
              "format": { "movie": "Movie", "other": "Other" },
              "nested": { "deep": { "leaf": "Leaf" } },
              "keep": "Kept in English",
              "account": { "copy": "Copy", "description": { "repeat": "Repeat" }, "new": { "other": "${d}{n} new" } },
              "category": { "one": "one", "other": "other" }
            }
        """,
        "de" to """
            {
              "order": "${d}{first} vor ${d}{second}",
              "count": { "one": "${d}{label}: ${d}{n} Element", "other": "${d}{label}: ${d}{n} Elemente für ${d}{who}" },
              "keep": "",
              "escaping": { "dollar": "Kostet ${d}{amount} ${d}" },
              "account": { "copy": "Kopieren" }
            }
        """,
        "pl" to """
            {
              "count": {
                "one": "${d}{label}: ${d}{n} element",
                "few": "${d}{label}: ${d}{n} elementy",
                "many": "${d}{label}: ${d}{n} elementów dla ${d}{who}",
                "other": "${d}{label}: ${d}{n} elementu"
              }
            }
        """,
        "ja" to """{ "only": { "other": "${d}{n}件" }, "category": $ALL_CATEGORIES }""",
        "pt" to """{ "title": "Topo (pt)", "keep": "Mantido (pt)", "category": $ALL_CATEGORIES }""",
        "pt_BR" to """{ "title": "Topo (pt-BR)" }""",
        "pt-PT" to """{ "title": "Topo (pt-PT)", "category": $ALL_CATEGORIES }""",
        "zh" to """{ "title": "zh", "category": $ALL_CATEGORIES }""",
        "zh-Hant" to """{ "keep": "zh-Hant" }""",
        "zh-TW" to """{ "title": "zh-TW" }""",
        // French only for Canada: it serves every French.
        "fr-CA" to """{ "title": "fr-CA", "category": $ALL_CATEGORIES }""",
        "ru" to """{ "category": $ALL_CATEGORIES }""",
        "ar" to """{ "category": $ALL_CATEGORIES }""",
    )

    /** A regional base with a file for its language: the base is the more specific of the two for its own tag. */
    private val usSources = mapOf(
        "en-US" to """{ "hi": "Hi 🇺🇸", "bye": "Bye (en-US)" }""",
        "en" to """{ "hi": "Hello" }""",
        "en-GB" to """{ "bye": "Cheerio" }""",
    )

    private lateinit var dir: File
    private lateinit var loader: ClassLoader
    private lateinit var usLoader: ClassLoader
    private lateinit var generated: Map<String, String>

    @BeforeAll
    fun compile() {
        dir = Files.createTempDirectory("strings-codegen").toFile()
        generated = render(sources, base = "en")
        loader = compile(generated, dir.resolve("main"))
        usLoader = compile(render(usSources, base = "en-US"), dir.resolve("us"))
    }

    private fun render(sources: Map<String, String>, base: String): Map<String, String> =
        KotlinRenderer(PACKAGE, "T", "i18n/*.i18n.json").render(CatalogReader.read(sources.map { (tag, json) ->
            StringsSource(tag, "$tag.i18n.json", json.trimIndent().encodeToByteArray())
        }, base = base))

    /** Compiles [generated] in [dir] and loads it. */
    private fun compile(generated: Map<String, String>, dir: File): ClassLoader {
        val src = dir.resolve("src")
        for ((path, text) in generated) src.resolve(path).apply { parentFile.mkdirs() }.writeText(text)
        val classpath = System.getProperty("strings.classpath").split(File.pathSeparator).map(::File)
        val out = dir.resolve("classes")
        val log = ByteArrayOutputStream()
        val messages = PrintingMessageCollector(PrintStream(log), MessageRenderer.PLAIN_FULL_PATHS, false)
        val compiler = K2JVMCompiler()
        val arguments = compiler.createArguments()
        // Common code, as in a multiplatform commonMain: the generated code may use common-only annotations (@ObjCName).
        val files = src.walk().filter { it.isFile }.map { it.path }.toList()
        compiler.parseArguments(
            arrayOf(
                "-no-stdlib", "-no-reflect", "-Werror", "-Xexplicit-api=strict", "-jvm-target", "17", "-Xmulti-platform",
                "-Xcommon-sources=${files.joinToString(",")}",
                "-classpath", classpath.joinToString(File.pathSeparator), "-d", out.path,
                *files.toTypedArray(),
            ),
            arguments,
        )
        val exit = compiler.exec(messages, Services.EMPTY, arguments)
        assertEquals(ExitCode.OK, exit, log.toString())
        // Runs on the classpath it compiled against, without the test's own libraries (the compiler's among them).
        val urls = (listOf(out) + classpath).map { it.toURI().toURL() }.toTypedArray()
        return URLClassLoader(urls, ClassLoader.getPlatformClassLoader())
    }

    @AfterAll
    fun cleanup() {
        dir.deleteRecursively()
    }

    private fun obj(name: String, from: ClassLoader = loader): Any = from.loadClass("$PACKAGE.$name").getField("INSTANCE").get(null)

    private fun get(obj: String, property: String, from: ClassLoader = loader): Any =
        obj(obj, from).let { it.javaClass.getMethod("get" + property.replaceFirstChar(Char::uppercaseChar)).invoke(it) }

    private fun call(obj: String, method: String, vararg args: Any, from: ClassLoader = loader): String = obj(obj, from).let { instance ->
        val types = args.map { if (it is Int) Int::class.javaPrimitiveType!! else it.javaClass }.toTypedArray()
        instance.javaClass.getMethod(method, *types).invoke(instance, *args) as String
    }

    private fun locale(tag: String, from: ClassLoader = loader) {
        obj("T", from).let { it.javaClass.getMethod("setLocale", String::class.java).invoke(it, tag) }
    }

    @Test
    fun literalTextSurvivesEscaping() {
        locale("en")
        assertEquals("Costs \$5, \$name and 7\$", call("EscapingStrings", "dollar", "7"))
        assertEquals("Say \"hi\" \\ back\\slash \\n \\u0041 \\\$", get("EscapingStrings", "quotes"))
        assertEquals("tab\there\nnew\r\u0001\u00ad\u2028end", get("EscapingStrings", "controls"))
        assertEquals("a /* b */ c */ /*", get("EscapingStrings", "comment"))
        assertEquals("Łódź … 😀 \ud800", get("EscapingStrings", "unicode"))
        assertEquals("ABtextA", call("EscapingStrings", "adjacent", "A", "B"))
        locale("de")
        assertEquals("Kostet 7 \$", call("EscapingStrings", "dollar", "7"))
    }

    @Test
    fun parametersFollowEnglishOrderAndTranslationsMayReorderThem() {
        locale("en")
        assertEquals("S then F then S", call("T", "order", "S", "F"))
        locale("de")
        assertEquals("F vor S", call("T", "order", "S", "F"))
    }

    @Test
    fun pluralTakesCountFirstThenParametersAndUsesEachLanguagesRules() {
        locale("en")
        assertEquals("L: 1 item", call("T", "count", 1, "L", "W"))
        assertEquals("L: 0 items for W", call("T", "count", 0, "L", "W"))
        locale("de")
        assertEquals("L: 1 Element", call("T", "count", 1, "L", "W"))
        assertEquals("L: 2 Elemente für W", call("T", "count", 2, "L", "W"))
        locale("pl")
        assertEquals("L: 1 element", call("T", "count", 1, "L", "W"))
        assertEquals("L: 22 elementy", call("T", "count", 22, "L", "W"))
        assertEquals("L: 5 elementów dla W", call("T", "count", 5, "L", "W"))
        assertEquals("L: 12 elementów dla W", call("T", "count", 12, "L", "W"))
        // Missing in pl: English text with English rules.
        assertEquals("3 things", call("T", "only", 3))
        locale("ja")
        assertEquals("1件", call("T", "only", 1))
    }

    @Test
    fun fallsBackPerKeyThroughTheLocaleChain() {
        locale("pt-BR")
        assertEquals("Topo (pt-BR)", get("T", "title"))
        assertEquals("Mantido (pt)", get("T", "keep"))
        assertEquals("S then F then S", call("T", "order", "S", "F"))
        // An empty translation is untranslated.
        locale("de")
        assertEquals("Kept in English", get("T", "keep"))
        locale("fi")
        assertEquals("Top level", get("T", "title"))
        assertEquals("fi", get("T", "locale"))
    }

    /** The categories CLDR 48 gives [numbers] in [tag]'s language, through a plural naming its forms by category. */
    private fun categories(tag: String, vararg numbers: Int): List<String> {
        locale(tag)
        return numbers.map { call("T", "category", it) }
    }

    /** CLDR lists sample integers for each category (`1, 21, 101~104, 1c6, …`; `1c6` is a compact 1 million). */
    @Test
    fun pluralsFollowCldrsSamplesInEveryLanguage() {
        val json = Cldr::class.java.getResourceAsStream("cldr/plurals.json")!!.use { it.readBytes().decodeToString() }
        val supplemental = (Json.parse(json) as JsonObject).members.getValue("supplemental") as JsonObject
        val languages = (supplemental.members.getValue("plurals-type-cardinal") as JsonObject).members
        val every = compile(render(languages.mapValues { """{ "category": $ALL_CATEGORIES }""" }, base = "en"), dir.resolve("cldr"))
        var checked = 0
        for ((tag, rules) in languages) {
            locale(tag, every)
            for ((rule, condition) in (rules as JsonObject).members) {
                val samples = (condition as JsonString).value.substringAfter("@integer", "").substringBefore("@decimal")
                for (sample in samples.split(',').map { it.trim() }.filter { it.isNotEmpty() && it != "…" && 'c' !in it }) {
                    for (count in sample.substringBefore('~').toInt()..sample.substringAfter('~').toInt()) {
                        assertEquals(rule.removePrefix("pluralRule-count-"), call("T", "category", count, from = every), "$tag: $count")
                        checked++
                    }
                }
            }
        }
        assertTrue(checked > languages.size * 10, "$checked samples in ${languages.size} languages")
    }

    @Test
    fun portuguesePluralsDependOnTheRegion() {
        assertEquals(listOf("one", "one", "other", "many"), categories("pt", 0, 1, 2, 1_000_000))
        // pt-BR has no category of its own: the pt file's, with Portuguese rules.
        assertEquals(listOf("one", "one"), categories("pt-BR", 0, 1))
        assertEquals(listOf("other", "one", "other", "many"), categories("pt-PT", 0, 1, 2, 1_000_000))
        assertEquals(listOf("other", "one"), categories("pt_pt", 0, 1))
    }

    @Test
    fun negativeCountsUseTheAbsoluteValue() {
        assertEquals(listOf("one", "one", "few"), categories("ru", -1, -21, -22))
        assertEquals(listOf("one"), categories("en", -1))
        // |Int.MIN_VALUE| overflows Int; 2147483648 % 100 = 48.
        assertEquals(listOf("many"), categories("ar", Int.MIN_VALUE))
    }

    /** The locale files [tag] reads, most specific first, the base left out. */
    private fun chain(tag: String, from: ClassLoader = loader): List<String> {
        val locales = obj("Locales", from)
        locales.javaClass.getMethod("select", String::class.java).invoke(locales, tag)
        @Suppress("UNCHECKED_CAST")
        val available = locales.javaClass.getMethod("getAvailable").invoke(locales) as List<String>
        return (locales.javaClass.getMethod("getChain").invoke(locales) as IntArray).map { available[it] }
    }

    /** The locale file whose strings [tag] shows first. */
    private fun resolve(tag: String, from: ClassLoader = loader): String =
        obj("Locales", from).let { it.javaClass.getMethod("resolve", String::class.java).invoke(it, tag) as String }

    @Test
    fun lookupFollowsCldrParentLocales() {
        assertEquals(listOf("pt-BR", "pt"), chain("pt-BR"))
        assertEquals(listOf("pt-BR", "pt"), chain("PT_br"))
        assertEquals(listOf("de"), chain(" de-AT "))
        assertEquals(listOf("de"), chain("de-CH-u-co-phonebk"))
        assertEquals(listOf("de"), chain("de-x-formal"))
        assertEquals(emptyList(), chain("x-klingon"))
        assertEquals(emptyList(), chain("en-GB"))
        assertEquals(emptyList(), chain(""))
        // CLDR's parent of the regions that write European Portuguese is pt-PT.
        for (region in listOf("AO", "mz", "CH", "LU", "FR")) assertEquals(listOf("pt-PT", "pt"), chain("pt-$region"), region)
        assertEquals(listOf("pt"), chain("pt-US"))
    }

    @Test
    fun theBaseEndsTheLookupWhereItIsMet() {
        assertEquals(emptyList(), chain("en-US", usLoader))
        assertEquals(emptyList(), chain("en_us", usLoader))
        assertEquals("en-US", resolve("en-US", usLoader))
        locale("en-US", usLoader)
        assertEquals("Hi 🇺🇸", get("T", "hi", usLoader))
        // Below the base's language: the en file, then the base per key.
        assertEquals(listOf("en"), chain("en-AU", usLoader))
        assertEquals("en", resolve("en", usLoader))
        locale("en-AU", usLoader)
        assertEquals("Hello", get("T", "hi", usLoader))
        assertEquals("Bye (en-US)", get("T", "bye", usLoader))
        assertEquals(listOf("en-GB", "en"), chain("en-GB", usLoader))
        locale("en-GB", usLoader)
        assertEquals("Cheerio", get("T", "bye", usLoader))
        assertEquals("Hello", get("T", "hi", usLoader))
    }

    @Test
    fun anExactFileComesFirstAndTraditionalChineseNeverFallsBackToSimplified() {
        assertEquals(listOf("zh-TW", "zh-Hant"), chain("zh-TW"))
        assertEquals(listOf("zh-TW", "zh-Hant"), chain("zh_tw"))
        assertEquals(listOf("zh-TW", "zh-Hant"), chain("zh-Hant-TW"))
        assertEquals("zh-TW", resolve("zh-TW"))
        assertEquals(listOf("zh-Hant"), chain("zh_HK"))
        assertEquals(listOf("zh-Hant"), chain("zh-MO"))
        assertEquals(listOf("zh-Hant"), chain("zh-Hant-SG"))
        assertEquals("zh-Hant", resolve("zh-HK"))
        assertEquals(listOf("zh"), chain("zh-CN"))
        assertEquals(listOf("zh"), chain("zh-Hans-TW"))
        assertEquals(listOf("zh"), chain("zh-Hans"))
        assertEquals(listOf("zh"), chain("zh"))
        locale("zh-TW")
        assertEquals("zh-TW", get("T", "title"))
        assertEquals("zh-Hant", get("T", "keep"))
        locale("zh-HK")
        assertEquals("Top level", get("T", "title"))
        assertEquals("zh-Hant", get("T", "keep"))
    }

    @Test
    fun aLanguageWithOnlyARegionalFileReadsItForEveryRegion() {
        assertEquals(listOf("fr-CA"), chain("fr"))
        assertEquals(listOf("fr-CA"), chain("fr-FR"))
        val locales = obj("Locales")
        fun hasStrings(tag: String) = locales.javaClass.getMethod("hasStrings", String::class.java).invoke(locales, tag)
        assertEquals("fr-CA", resolve("fr-BE"))
        assertEquals("en", resolve("fi"))
        assertEquals(true, hasStrings("en-AU"))
        assertEquals(true, hasStrings("pt-MZ"))
        assertEquals(false, hasStrings("fi"))
    }

    /** The generated `Locales` of a catalog with one string in each of [tags], the base first. */
    private fun catalogOf(vararg tags: String): ClassLoader {
        val sources = tags.associateWith { """{ "text": "$it" }""" }
        return compile(render(sources, base = tags[0]), dir.resolve(tags.joinToString("+")))
    }

    private fun hasStrings(tag: String, from: ClassLoader): Boolean =
        obj("Locales", from).let { it.javaClass.getMethod("hasStrings", String::class.java).invoke(it, tag) as Boolean }

    @Test
    fun aParentInAnotherLanguageServesItsChildren() {
        val no = catalogOf("en", "no", "fr")
        for (tag in listOf("nb-NO", "nb", "nn-NO", "no-NO")) {
            assertEquals(listOf("no"), chain(tag, no), tag)
            assertEquals(true, hasStrings(tag, no), tag)
        }
        assertEquals(listOf("fr"), chain("ht", no))
        val both = catalogOf("en", "nb", "no")
        assertEquals(listOf("nb", "no"), chain("nb-NO", both))
        assertEquals(listOf("no"), chain("nn-NO", both))
        // hi-Latn's parent is en-IN, whose own parent is en-001.
        assertEquals(listOf("en-001", "en"), chain("hi-Latn", catalogOf("de", "en", "en-001")))
        val base = catalogOf("no", "en")
        assertEquals("no", resolve("nb-NO", base))
        assertEquals(true, hasStrings("nb-NO", base))
    }

    @Test
    fun aScriptOnlyFileServesTagsWithoutTheScript() {
        val hans = catalogOf("en", "zh-Hans", "sr-Cyrl")
        for (tag in listOf("zh", "zh-CN", "zh-SG", "zh-Hans-CN")) assertEquals(listOf("zh-Hans"), chain(tag, hans), tag)
        for (tag in listOf("zh-TW", "zh-Hant", "zh-HK")) assertEquals(false, hasStrings(tag, hans), tag)
        for (tag in listOf("sr", "sr-RS", "sr-Cyrl-RS")) assertEquals(listOf("sr-Cyrl"), chain(tag, hans), tag)
        assertEquals(false, hasStrings("sr-Latn-RS", hans))
    }

    @Test
    fun noOtherScriptThanTheTagNamesIsRead() {
        val latin = catalogOf("en", "sr-Latn")
        assertEquals(listOf("sr-Latn"), chain("sr-RS", latin))
        assertEquals(emptyList(), chain("sr-Cyrl", latin))
        assertEquals(emptyList(), chain("sr-Cyrl-RS", latin))
        assertEquals(emptyList(), chain("sr-Latn", catalogOf("en", "sr-RS")))
        // With both, a tag without a script gets the language's usual one.
        val both = catalogOf("en", "sr-Cyrl", "sr-Latn", "uz-Cyrl", "uz-Latn")
        assertEquals(listOf("sr-Cyrl"), chain("sr-RS", both))
        assertEquals(listOf("sr-Latn"), chain("sr-Latn-ME", both))
        assertEquals(listOf("uz-Latn"), chain("uz-UZ", both))
    }

    @Test
    fun groupsNestAndAnOtherKeyBesideOthersIsAString() {
        locale("en")
        assertEquals("Leaf", get(get("T", "nested").javaClass.simpleName, "deep").let { get(it.javaClass.simpleName, "leaf") })
        assertEquals("Other", get("FormatStrings", "other"))
        assertEquals("Movie", get("FormatStrings", "movie"))
    }

    @Test
    fun keysThatArePoorSwiftNamesKeepTheirKotlinNamesAndAreReadAsKeyTextInSwift() {
        locale("de")
        assertEquals("Kopieren", get("AccountStrings", "copy"))
        assertEquals("Repeat", get("AccountDescriptionStrings", "repeat"))
        assertEquals("3 new", call("AccountStrings", "new", 3))
        assertEquals("AccountDescriptionStrings", get("AccountStrings", "description").javaClass.simpleName)
        val account = generated.getValue("sample/strings/AccountStrings.kt")
        for (key in listOf("copy", "description", "repeat", "new")) {
            assertEquals(1, Regex("""@ObjCName\("${key}Text"\)\n\s*public (val|fun) $key\b""").findAll(account).count(), account)
        }
        assertEquals(false, "@ObjCName" in generated.getValue("sample/strings/T.kt"))
    }

    private companion object {
        /** The generated code's package. */
        const val PACKAGE = "sample.strings"

        /** A plural whose every form is its category's name. */
        const val ALL_CATEGORIES = """{ "zero": "zero", "one": "one", "two": "two", "few": "few", "many": "many", "other": "other" }"""
    }
}
