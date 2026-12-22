package dev.edde746.strings

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Each message names the file, the line, the key and what is wrong with it. */
class ValidationTest {
    private fun source(fileName: String, json: String) = StringsSource("i18n/$fileName", fileName, json.encodeToByteArray())

    private fun errors(
        vararg sources: StringsSource,
        base: String = "en",
        packageName: String = "sample.strings",
        objectName: String = "T",
    ): List<String> = assertFailsWith<StringsException> {
        render(*sources, base = base, packageName = packageName, objectName = objectName)
    }.errors

    private fun render(
        vararg sources: StringsSource,
        base: String = "en",
        swiftNames: Boolean = true,
        packageName: String = "sample.strings",
        objectName: String = "T",
    ): Map<String, String> = KotlinRenderer(packageName, objectName, "i18n/*.i18n.json")
        .render(CatalogReader.read(sources.toList(), base, swiftNames))

    private fun enErrors(json: String) = errors(source("en.i18n.json", json))

    /** What an error message must hold: where it is ("file:line: key", the message's start) and [words] on the problem. */
    private class Problem(val where: String, vararg val words: String)

    private fun assertProblems(errors: List<String>, vararg expected: Problem) {
        assertEquals(expected.size, errors.size, errors.toString())
        for ((error, problem) in errors.zip(expected)) {
            assertTrue(error.startsWith("${problem.where}:") && problem.words.all { it in error.removePrefix(problem.where) }, error)
        }
    }

    private val en = source(
        "en.i18n.json",
        """
        {
          "player": {
            "paused": "Paused",
            "position": "${'$'}{position} / ${'$'}{duration}",
            "tracks": { "one": "${'$'}{n} track", "other": "${'$'}{n} tracks in ${'$'}{title}" }
          }
        }
        """.trimIndent(),
    )

    private fun deErrors(json: String) = errors(en, source("de.i18n.json", json))

    @Test
    fun invalidJsonNamesFileLineAndColumn() {
        assertProblems(enErrors("{\n  \"a\": \"x\",\n}"), Problem("i18n/en.i18n.json:3:1", "JSON", "'}'"))
        assertProblems(enErrors("""{"a": "x", "a": "y"}"""), Problem("i18n/en.i18n.json:1:12", "duplicate", "\"a\""))
        assertProblems(enErrors("""{"a": "x"""), Problem("i18n/en.i18n.json:1:9", "unterminated"))
        val notUtf8 = byteArrayOf('"'.code.toByte(), 0xC3.toByte(), '"'.code.toByte())
        assertProblems(errors(StringsSource("i18n/en.i18n.json", "en.i18n.json", notUtf8)), Problem("i18n/en.i18n.json", "UTF-8"))
        assertProblems(enErrors("[]"), Problem("i18n/en.i18n.json:1", "array"))
        assertProblems(enErrors("[".repeat(100_000)), Problem("i18n/en.i18n.json:1:65", "deeper"))
    }

    @Test
    fun valuesMustBeStringsOrObjects() {
        assertProblems(enErrors("{\"a\": {\n\"b\": 5}}"), Problem("i18n/en.i18n.json:2: a.b", "number"))
    }

    @Test
    fun pluralWithoutOther() {
        assertProblems(enErrors("""{"tracks": {"one": "x", "few": "y"}}"""), Problem("i18n/en.i18n.json:1: tracks", "\"other\""))
        // A translation needs "other" too, once its empty forms (untranslated, so falling back) are dropped.
        assertProblems(
            deErrors("""{"player": {"tracks": {"one": "${'$'}{n} Spur", "other": ""}}}"""),
            Problem("i18n/de.i18n.json:1: player.tracks", "\"other\""),
        )
    }

    @Test
    fun unknownPluralCategory() {
        assertProblems(
            enErrors("""{"tracks": {"one": "x", "several": "y", "other": "z"}}"""),
            Problem("i18n/en.i18n.json:1: tracks", "category", "\"several\""),
        )
        // The base decides the shape: a translated plural is checked even when it only has "other" and a typo.
        assertProblems(
            deErrors("{\"player\": {\"tracks\": {\n\"other\": \"${'$'}{n} Spuren in ${'$'}{title}\",\n\"othr\": \"x\"}}}"),
            Problem("i18n/de.i18n.json:3: player.tracks", "category", "\"othr\""),
        )
    }

    @Test
    fun translationKeyMissingFromEnglish() {
        assertProblems(deErrors("""{"player": {"stopped": "Gestoppt"}}"""), Problem("i18n/de.i18n.json:1: player.stopped", "not in en.i18n.json"))
    }

    @Test
    fun translationParametersMustMatchEnglish() {
        assertProblems(
            deErrors("""{"player": {"position": "${'$'}{position}"}}"""),
            Problem("i18n/de.i18n.json:1: player.position", "{position}", "{duration, position}"),
        )
        assertProblems(
            deErrors("""{"player": {"position": "${'$'}{position} / ${'$'}{dauer}"}}"""),
            Problem("i18n/de.i18n.json:1: player.position", "{dauer, position}", "{duration, position}"),
        )
        // In plurals the count n is always available; the other parameters are compared across all forms.
        assertProblems(
            deErrors("""{"player": {"tracks": {"one": "Eine Spur", "other": "${'$'}{n} Spuren"}}}"""),
            Problem("i18n/de.i18n.json:1: player.tracks", "{}", "{title}"),
        )
    }

    @Test
    fun translationMustKeepEnglishShape() {
        assertProblems(deErrors("""{"player": {"tracks": "${'$'}{n} Spuren"}}"""), Problem("i18n/de.i18n.json:1: player.tracks", "plural", "a string"))
        assertProblems(deErrors("""{"player": "x"}"""), Problem("i18n/de.i18n.json:1: player", "group", "a string"))
    }

    @Test
    fun keysMustBeKotlinIdentifiers() {
        assertProblems(
            enErrors("""{"foo-bar": "a", "g": {"class": "b"}, "Upper": "c", "2fa": "d", "locale": "e", "ok_key2": "f"}"""),
            Problem("i18n/en.i18n.json:1: foo-bar", "must match"),
            Problem("i18n/en.i18n.json:1: g.class", "keyword"),
            Problem("i18n/en.i18n.json:1: Upper", "must match"),
            Problem("i18n/en.i18n.json:1: 2fa", "must match"),
            Problem("i18n/en.i18n.json:1: locale", "reserved"),
        )
    }

    @Test
    fun aKeySwiftReadsUnderAnotherNameMayNotMeetThatName() {
        // `copy` is read as `copyText` in Swift (an NSObject member name); `switch` as `switchText` (a Swift keyword).
        // Without such a neighbour (`description`) the key is fine.
        assertProblems(
            enErrors("""{"account": {"copy": "a", "copyText": "b", "description": "c"}, "switch": {"x": "d"}, "switchText": "e"}"""),
            Problem("i18n/en.i18n.json:1: account.copy", "Swift", "copyText"),
            Problem("i18n/en.i18n.json:1: switch", "Swift", "switchText"),
        )
    }

    @Test
    fun withoutSwiftNamesAKeyAndItsSwiftNameMayMeet() {
        val files = render(source("en.i18n.json", """{"account": {"copy": "a", "copyText": "b"}}"""), swiftNames = false)
        assertEquals(false, files.values.any { "@ObjCName" in it })
    }

    @Test
    fun linkedTranslationsFail() {
        assertProblems(
            enErrors("""{"a": "A", "b": "See @:a", "c": "See @:{a}", "d": "Time 10@: 5"}"""),
            Problem("i18n/en.i18n.json:1: b", "linked", "@:a"),
            Problem("i18n/en.i18n.json:1: c", "linked", "@:{a"),
        )
    }

    @Test
    fun parametersMustBeWellFormed() {
        assertProblems(
            enErrors("""{"a": "Hi ${'$'}{first name}", "b": "${'$'}{in}", "c": "x ${'$'}{open", "d": "${'$'} and ${'$'}name stay literal \\${'$'}"}"""),
            Problem("i18n/en.i18n.json:1: a", "parameter", "\"${'$'}{first name}\""),
            Problem("i18n/en.i18n.json:1: b", "parameter", "\"${'$'}{in}\""),
            Problem("i18n/en.i18n.json:1: c", "parameter", "\"${'$'}{open\""),
        )
    }

    @Test
    fun packageAndObjectNamesMustBeUsableAndTheirOwn() {
        val en = source("en.i18n.json", """{"title": "x"}""")
        val (packageError, objectError) = errors(en, packageName = "sample.when", objectName = "strings")
        assertTrue("packageName \"sample.when\"" in packageError && "keyword" in packageError, packageError)
        assertTrue("objectName \"strings\"" in objectError && "must match" in objectError, objectError)
        val taken = errors(en, objectName = "Locales").single()
        assertTrue("objectName \"Locales\"" in taken && "generated class" in taken, taken)
        assertProblems(
            errors(source("en.i18n.json", """{"app": {"title": "x"}}"""), objectName = "APPStrings"),
            Problem("i18n/en.i18n.json:1: app", "AppStrings", "objectName"),
        )
    }

    @Test
    fun pluralFormsNeedTheLanguagesCldrRules() {
        val en = source("en.i18n.json", """{"items": {"one": "item", "other": "items"}, "all": {"other": "all"}}""")
        assertProblems(
            errors(en, source("tlh.i18n.json", """{"items": {"one": "x", "other": "y"}}""")),
            Problem("i18n/tlh.i18n.json", "plural rules", "tlh"),
        )
        // Plurals with only "other" need no rules.
        render(en, source("tlh.i18n.json", """{"items": {"other": "y"}, "all": {"other": "z"}}"""))
    }

    @Test
    fun localeFiles() {
        val missing = errors(source("de.i18n.json", "{}")).single()
        assertTrue("no en.i18n.json" in missing && "i18n/de.i18n.json" in missing, missing)
        assertProblems(
            errors(en, source("english.i18n.json", "{}"), source("pt-BR.i18n.json", "{}"), source("pt_br.i18n.json", "{}")),
            Problem("i18n/english.i18n.json", "language tag"),
            Problem("i18n/pt_br.i18n.json", "pt-BR", "already defined", "i18n/pt-BR.i18n.json"),
        )
        // One locale each: Chinese is Simplified, and Taiwan's Traditional, unless the tag says otherwise.
        assertProblems(
            errors(en, source("zh.i18n.json", "{}"), source("zh-Hans.i18n.json", "{}"), source("zh-TW.i18n.json", "{}"), source("zh-Hant-TW.i18n.json", "{}")),
            Problem("i18n/zh-TW.i18n.json", "already defined", "i18n/zh-Hant-TW.i18n.json"),
            Problem("i18n/zh.i18n.json", "already defined", "i18n/zh-Hans.i18n.json"),
        )
    }

    @Test
    fun aBrokenBaseFileIsNotAlsoReportedMissing() {
        assertProblems(errors(source("en_US.i18n.json", "{"), base = "en-US"), Problem("i18n/en_US.i18n.json:1:2", "JSON"))
    }

    @Test
    fun anyLocaleCanBeTheBase() {
        assertProblems(
            errors(source("de.i18n.json", """{"player": {"position": "-"}}"""), source("en.i18n.json", """{"player": {"paused": "Paused"}}"""), base = "de"),
            Problem("i18n/en.i18n.json:1: player.paused", "not in de.i18n.json"),
        )
    }

    @Test
    fun groupsThatWouldShareAClassName() {
        assertProblems(
            enErrors("""{"a": {"bC": {"x": "1"}}, "aB": {"c": {"x": "2"}}, "ab": {"y": "3"}}"""),
            Problem("i18n/en.i18n.json:1: aB.c", "ABCStrings", "a.bC"),
            // Class files that differ only in case are one file on macOS and Windows.
            Problem("i18n/en.i18n.json:1: ab", "AbStrings", "aB"),
        )
    }

    @Test
    fun everyProblemIsReportedAtOnce() {
        assertProblems(
            errors(
                en,
                source("de.i18n.json", "{\"player\": {\n\"paused\": \"Pausiert\",\n\"stopped\": \"Gestoppt\",\n\"position\": \"–\"}}"),
                source("fr.i18n.json", ""),
            ),
            Problem("i18n/fr.i18n.json:1:1", "JSON"),
            Problem("i18n/de.i18n.json:3: player.stopped", "not in en.i18n.json"),
            Problem("i18n/de.i18n.json:4: player.position", "parameters"),
        )
    }
}
