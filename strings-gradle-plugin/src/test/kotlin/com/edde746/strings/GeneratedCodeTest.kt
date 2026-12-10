package com.edde746.strings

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

/**
 * Generates code from a fixture catalog, compiles it with a small runtime (`src/test/runtime`; `-Werror`, so the output
 * is also warning-free) on the standard library alone and calls it, so escaping, signatures and fallback are checked
 * as behavior rather than as text.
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
              "account": { "copy": "Copy", "description": { "repeat": "Repeat" }, "new": { "other": "${d}{n} new" } }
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
        "ja" to """{ "only": { "other": "${d}{n}件" } }""",
        "pt" to """{ "title": "Topo (pt)", "keep": "Mantido (pt)" }""",
        "pt_BR" to """{ "title": "Topo (pt-BR)" }""",
    )

    private lateinit var dir: File
    private lateinit var loader: ClassLoader
    private lateinit var generated: Map<String, String>

    @BeforeAll
    fun compile() {
        dir = Files.createTempDirectory("strings-codegen").toFile()
        generated = KotlinRenderer(PACKAGE, "T", "i18n/*.i18n.json").render(CatalogReader.read(sources.map { (tag, json) ->
            StringsSource(tag, "$tag.i18n.json", json.trimIndent().encodeToByteArray())
        }, base = "en"))
        val src = dir.resolve("src")
        for ((path, text) in generated) src.resolve(path).apply { parentFile.mkdirs() }.writeText(text)
        val runtime = File(System.getProperty("strings.runtime")).walk().filter { it.isFile }.toList()
        val classpath = System.getProperty("strings.classpath").split(File.pathSeparator).map(::File)
        val out = dir.resolve("classes")
        val log = ByteArrayOutputStream()
        val messages = PrintingMessageCollector(PrintStream(log), MessageRenderer.PLAIN_FULL_PATHS, false)
        val compiler = K2JVMCompiler()
        val arguments = compiler.createArguments()
        // Common code, as in a multiplatform commonMain: the generated code may use common-only annotations (@ObjCName).
        val files = (src.walk().filter { it.isFile } + runtime).map { it.path }.toList()
        compiler.parseArguments(
            arrayOf(
                "-no-stdlib", "-no-reflect", "-Werror", "-jvm-target", "17", "-Xmulti-platform",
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
        loader = URLClassLoader(urls, ClassLoader.getPlatformClassLoader())
    }

    @AfterAll
    fun cleanup() {
        dir.deleteRecursively()
    }

    private fun obj(name: String): Any = loader.loadClass("$PACKAGE.$name").getField("INSTANCE").get(null)

    private fun get(obj: String, property: String): Any =
        obj(obj).let { it.javaClass.getMethod("get" + property.replaceFirstChar(Char::uppercaseChar)).invoke(it) }

    private fun call(obj: String, method: String, vararg args: Any): String = obj(obj).let { instance ->
        val types = args.map { if (it is Int) Int::class.javaPrimitiveType!! else it.javaClass }.toTypedArray()
        instance.javaClass.getMethod(method, *types).invoke(instance, *args) as String
    }

    private fun locale(tag: String) {
        obj("T").let { it.javaClass.getMethod("setLocale", String::class.java).invoke(it, tag) }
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
        locale("fr")
        assertEquals("Top level", get("T", "title"))
        assertEquals("fr", get("T", "locale"))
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
            assertEquals(1, Regex("""@ObjCName\("${key}Text"\)\n\s*(val|fun) $key\b""").findAll(account).count(), account)
        }
        assertEquals(false, "@ObjCName" in generated.getValue("sample/strings/T.kt"))
    }

    private companion object {
        /** The test runtime's package. */
        const val PACKAGE = "sample.strings"
    }
}
