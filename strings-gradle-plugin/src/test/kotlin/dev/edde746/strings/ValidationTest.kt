package dev.edde746.strings

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ValidationTest {
    private fun source(fileName: String, json: String) = StringsSource("i18n/$fileName", fileName, json.encodeToByteArray())

    private fun errors(
        vararg sources: StringsSource,
        base: String = "en",
        locales: List<String> = emptyList(),
        interpolation: Interpolation = Interpolation.BRACES,
        swiftNames: Boolean = true,
        packageName: String = "sample.strings",
        objectName: String = "T",
    ): List<String> = assertFailsWith<StringsException> {
        render(*sources, base = base, locales = locales, interpolation = interpolation, swiftNames = swiftNames, packageName = packageName, objectName = objectName)
    }.message!!.lines()

    private fun render(
        vararg sources: StringsSource,
        base: String = "en",
        locales: List<String> = emptyList(),
        interpolation: Interpolation = Interpolation.BRACES,
        swiftNames: Boolean = true,
        packageName: String = "sample.strings",
        objectName: String = "T",
    ): Map<String, String> = KotlinRenderer(packageName, objectName, "i18n/*.i18n.json")
        .render(CatalogReader.read(sources.toList(), base, locales, interpolation, swiftNames))

    private fun enErrors(json: String) = errors(source("en.i18n.json", json))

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
        assertEquals(
            listOf("i18n/en.i18n.json:3:1: invalid JSON: expected a quoted key, found '}'"),
            enErrors("{\n  \"a\": \"x\",\n}"),
        )
        assertEquals(listOf("i18n/en.i18n.json:1:12: invalid JSON: duplicate key \"a\""), enErrors("""{"a": "x", "a": "y"}"""))
        assertEquals(listOf("i18n/en.i18n.json:1:9: invalid JSON: unterminated string"), enErrors("""{"a": "x"""))
        assertEquals(listOf("i18n/en.i18n.json: invalid JSON: not UTF-8"), errors(StringsSource("i18n/en.i18n.json", "en.i18n.json", byteArrayOf('"'.code.toByte(), 0xC3.toByte(), '"'.code.toByte()))))
        assertEquals(listOf("i18n/en.i18n.json:1: the top level must be an object, found an array"), enErrors("[]"))
        assertEquals(listOf("i18n/en.i18n.json:1:65: invalid JSON: nested deeper than 64 levels"), enErrors("[".repeat(100_000)))
    }

    @Test
    fun valuesMustBeStringsOrObjects() {
        assertEquals(listOf("i18n/en.i18n.json:2: a.b: expected a string or an object, found a number"), enErrors("{\"a\": {\n\"b\": 5}}"))
    }

    @Test
    fun pluralWithoutOther() {
        assertEquals(listOf("i18n/en.i18n.json:1: tracks: plural has no \"other\" form"), enErrors("""{"tracks": {"one": "x", "few": "y"}}"""))
        // A translation needs "other" too, once its empty forms (untranslated, so falling back) are dropped.
        assertEquals(
            listOf("i18n/de.i18n.json:1: player.tracks: plural has no \"other\" form"),
            deErrors("""{"player": {"tracks": {"one": "${'$'}{n} Spur", "other": ""}}}"""),
        )
    }

    @Test
    fun unknownPluralCategory() {
        assertEquals(
            listOf(
                "i18n/en.i18n.json:1: tracks: unknown plural category \"several\" (allowed: zero, one, two, few, many, other)",
            ),
            enErrors("""{"tracks": {"one": "x", "several": "y", "other": "z"}}"""),
        )
        // The base decides the shape: a translated plural is checked even when it only has "other" and a typo.
        assertEquals(
            listOf("i18n/de.i18n.json:3: player.tracks: unknown plural category \"othr\" (allowed: zero, one, two, few, many, other)"),
            deErrors("{\"player\": {\"tracks\": {\n\"other\": \"${'$'}{n} Spuren in ${'$'}{title}\",\n\"othr\": \"x\"}}}"),
        )
    }

    @Test
    fun translationKeyMissingFromEnglish() {
        assertEquals(
            listOf("i18n/de.i18n.json:1: player.stopped: not in en.i18n.json (every key must exist in the base locale)"),
            deErrors("""{"player": {"stopped": "Gestoppt"}}"""),
        )
    }

    @Test
    fun translationParametersMustMatchEnglish() {
        assertEquals(
            listOf("i18n/de.i18n.json:1: player.position: parameters {position} differ from en.i18n.json {duration, position}"),
            deErrors("""{"player": {"position": "${'$'}{position}"}}"""),
        )
        assertEquals(
            listOf("i18n/de.i18n.json:1: player.position: parameters {dauer, position} differ from en.i18n.json {duration, position}"),
            deErrors("""{"player": {"position": "${'$'}{position} / ${'$'}{dauer}"}}"""),
        )
        // In plurals the count n is always available; the other parameters are compared across all forms.
        assertEquals(
            listOf("i18n/de.i18n.json:1: player.tracks: parameters {} differ from en.i18n.json {title}"),
            deErrors("""{"player": {"tracks": {"one": "Eine Spur", "other": "${'$'}{n} Spuren"}}}"""),
        )
    }

    @Test
    fun translationMustKeepEnglishShape() {
        assertEquals(
            listOf("i18n/de.i18n.json:1: player.tracks: expected a plural object as in en.i18n.json, found a string"),
            deErrors("""{"player": {"tracks": "${'$'}{n} Spuren"}}"""),
        )
        assertEquals(listOf("i18n/de.i18n.json:1: player: expected a group as in en.i18n.json, found a string"), deErrors("""{"player": "x"}"""))
    }

    @Test
    fun keysMustBeKotlinIdentifiers() {
        assertEquals(
            listOf(
                "i18n/en.i18n.json:1: foo-bar: key must match [a-z][A-Za-z0-9_]* and not be a Kotlin keyword",
                "i18n/en.i18n.json:1: g.class: key must match [a-z][A-Za-z0-9_]* and not be a Kotlin keyword",
                "i18n/en.i18n.json:1: Upper: key must match [a-z][A-Za-z0-9_]* and not be a Kotlin keyword",
                "i18n/en.i18n.json:1: 2fa: key must match [a-z][A-Za-z0-9_]* and not be a Kotlin keyword",
                "i18n/en.i18n.json:1: locale: reserved at the top level (the accessor object's own locale)",
            ),
            enErrors("""{"foo-bar": "a", "g": {"class": "b"}, "Upper": "c", "2fa": "d", "locale": "e", "ok_key2": "f"}"""),
        )
    }

    @Test
    fun aKeySwiftReadsUnderAnotherNameMayNotMeetThatName() {
        // `copy` is read as `copyText` in Swift (an NSObject member name); `switch` as `switchText` (a Swift keyword).
        // Without such a neighbour (`description`) the key is fine.
        assertEquals(
            listOf(
                "i18n/en.i18n.json:1: account.copy: Swift reads it as copyText, a key of the same group; rename one of them",
                "i18n/en.i18n.json:1: switch: Swift reads it as switchText, a key of the same group; rename one of them",
            ),
            enErrors("""{"account": {"copy": "a", "copyText": "b", "description": "c"}, "switch": {"x": "d"}, "switchText": "e"}"""),
        )
    }

    @Test
    fun withoutSwiftNamesAKeyAndItsSwiftNameMayMeet() {
        val files = render(source("en.i18n.json", """{"account": {"copy": "a", "copyText": "b"}}"""), swiftNames = false)
        assertEquals(false, files.values.any { "@ObjCName" in it })
    }

    @Test
    fun linkedTranslationsFail() {
        assertEquals(
            listOf(
                "i18n/en.i18n.json:1: b: linked translation \"@:a…\" isn't supported: write the text out",
                "i18n/en.i18n.json:1: c: linked translation \"@:{a…\" isn't supported: write the text out",
            ),
            enErrors("""{"a": "A", "b": "See @:a", "c": "See @:{a}", "d": "Time 10@: 5"}"""),
        )
    }

    @Test
    fun dartInterpolationReadsDollarNamesAndOnlyBackslashDollar() {
        val rule = "use ${'$'}{name} or ${'$'}name with a name matching [a-z][A-Za-z0-9_]*, not a Kotlin keyword"
        assertEquals(
            listOf(
                "i18n/en.i18n.json:1: a: malformed parameter \"${'$'}{first name}\": $rule",
                "i18n/en.i18n.json:1: d: malformed parameter \"${'$'}5\": $rule",
                "i18n/en.i18n.json:1: e: malformed parameter \"${'$'}Name\": $rule",
                "i18n/en.i18n.json:1: f: malformed parameter \"${'$'}{n: int}\": $rule",
                "i18n/en.i18n.json:1: g: malformed parameter \"${'$'}when\": $rule",
            ),
            errors(
                source(
                    "en.i18n.json",
                    """{"a": "Hi ${'$'}{first name}", "d": "Costs ${'$'}5", "e": "${'$'}Name", "f": "${'$'}{n: int}", "g": "${'$'}when",""" +
                        """ "h": "${'$'} and \\${'$'}name stay literal, as does 5${'$'}"}""",
                ),
                interpolation = Interpolation.DART,
            ),
        )
        val backslash = "a backslash may only escape ${'$'} (\\${'$'} is a literal ${'$'}); slang reads any other as a Dart string escape"
        assertEquals(
            listOf("i18n/en.i18n.json:1: a: $backslash", "i18n/en.i18n.json:1: b: $backslash"),
            errors(
                source("en.i18n.json", """{"a": "C:\\Users", "b": "line\\n", "c": "\\${'$'}{x} costs \\${'$'}5"}"""),
                interpolation = Interpolation.DART,
            ),
        )
    }

    @Test
    fun packageAndObjectNamesMustBeUsableAndTheirOwn() {
        val en = source("en.i18n.json", """{"title": "x"}""")
        assertEquals(
            listOf(
                "packageName \"sample.when\": each dot-separated part must match [A-Za-z_][A-Za-z0-9_]* and not be a Kotlin keyword",
                "objectName \"strings\" must match [A-Z][A-Za-z0-9_]*, a Kotlin class name that no key or parameter can shadow",
            ),
            errors(en, packageName = "sample.when", objectName = "strings"),
        )
        assertEquals(
            listOf("objectName \"Locales\" is the name of a generated class (Locales, LocaleTable, PluralCategory)"),
            errors(en, objectName = "Locales"),
        )
        assertEquals(
            listOf("objectName \"String\" is a standard library class the generated code uses (Array, Boolean, Int, IntArray, List, Map, OptIn, String)"),
            errors(en, objectName = "String"),
        )
        assertEquals(
            listOf("i18n/en.i18n.json:1: app: generates class AppStrings, as does objectName (ignoring case); rename one of them"),
            errors(source("en.i18n.json", """{"app": {"title": "x"}}"""), objectName = "APPStrings"),
        )
    }

    @Test
    fun pluralFormsNeedTheLanguagesCldrRules() {
        val en = source("en.i18n.json", """{"items": {"one": "item", "other": "items"}, "all": {"other": "all"}}""")
        assertEquals(
            listOf("i18n/tlh.i18n.json: CLDR 48 has no plural rules for tlh, so its plurals can't choose a form; give them only \"other\""),
            errors(en, source("tlh.i18n.json", """{"items": {"one": "x", "other": "y"}}""")),
        )
        // Plurals with only "other" need no rules.
        render(en, source("tlh.i18n.json", """{"items": {"other": "y"}, "all": {"other": "z"}}"""))
    }

    @Test
    fun parametersMustBeWellFormed() {
        assertEquals(
            listOf(
                "i18n/en.i18n.json:1: a: malformed parameter \"${'$'}{first name}\": use ${'$'}{name} with a name matching [a-z][A-Za-z0-9_]*, not a Kotlin keyword",
                "i18n/en.i18n.json:1: b: malformed parameter \"${'$'}{in}\": use ${'$'}{name} with a name matching [a-z][A-Za-z0-9_]*, not a Kotlin keyword",
                "i18n/en.i18n.json:1: c: malformed parameter \"${'$'}{open\": use ${'$'}{name} with a name matching [a-z][A-Za-z0-9_]*, not a Kotlin keyword",
            ),
            // Braces, the default: `$name` and backslashes are text.
            enErrors("""{"a": "Hi ${'$'}{first name}", "b": "${'$'}{in}", "c": "x ${'$'}{open", "d": "${'$'} and ${'$'}name stay literal \\${'$'}"}"""),
        )
    }

    @Test
    fun localeFiles() {
        assertEquals(
            listOf("no en.i18n.json among [i18n/de.i18n.json]: en is the base locale and defines every string"),
            errors(source("de.i18n.json", "{}")),
        )
        assertEquals(
            listOf(
                "i18n/english.i18n.json: file name must be <language tag>.i18n.json, with a language tag such as en, pt-BR or zh-Hant (2-3 letters, then subtags of 1-8 letters or digits)",
                "i18n/pt_br.i18n.json: locale pt-BR is already defined by i18n/pt-BR.i18n.json",
            ),
            errors(en, source("english.i18n.json", "{}"), source("pt-BR.i18n.json", "{}"), source("pt_br.i18n.json", "{}")),
        )
    }

    @Test
    fun anyLocaleCanBeTheBase() {
        assertEquals(
            listOf("i18n/en.i18n.json:1: player.paused: not in de.i18n.json (every key must exist in the base locale)"),
            errors(source("de.i18n.json", """{"player": {"position": "-"}}"""), source("en.i18n.json", """{"player": {"paused": "Paused"}}"""), base = "de"),
        )
    }

    @Test
    fun aLocaleListReadsOnlyItsLocalesAndEachMustExist() {
        // fr is unlisted: not even its invalid JSON is read.
        assertEquals(
            listOf("no pt-BR.i18n.json among [i18n/en.i18n.json, i18n/de.i18n.json, i18n/fr.i18n.json]: the locale is listed"),
            errors(en, source("de.i18n.json", "{}"), source("fr.i18n.json", ""), locales = listOf("en", "de", "pt_br")),
        )
        val catalog = CatalogReader.read(listOf(en, source("de.i18n.json", "{}"), source("fr.i18n.json", "")), "en", listOf("de"))
        assertEquals(listOf("en", "de"), catalog.locales.map { it.tag })
    }

    @Test
    fun groupsThatWouldShareAClassName() {
        assertEquals(
            listOf(
                "i18n/en.i18n.json:1: aB.c: generates class ABCStrings, as does a.bC (ignoring case); rename one of them",
                // Class files that differ only in case are one file on macOS and Windows.
                "i18n/en.i18n.json:1: ab: generates class AbStrings, as does aB (ignoring case); rename one of them",
            ),
            enErrors("""{"a": {"bC": {"x": "1"}}, "aB": {"c": {"x": "2"}}, "ab": {"y": "3"}}"""),
        )
    }

    @Test
    fun everyProblemIsReportedAtOnce() {
        assertEquals(
            listOf(
                "i18n/fr.i18n.json:1:1: invalid JSON: expected a value, found the end of the file",
                "i18n/de.i18n.json:3: player.stopped: not in en.i18n.json (every key must exist in the base locale)",
                "i18n/de.i18n.json:4: player.position: parameters {} differ from en.i18n.json {duration, position}",
            ),
            errors(
                en,
                source("de.i18n.json", "{\"player\": {\n\"paused\": \"Pausiert\",\n\"stopped\": \"Gestoppt\",\n\"position\": \"–\"}}"),
                source("fr.i18n.json", ""),
            ),
        )
    }
}
