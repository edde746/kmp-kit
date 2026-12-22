package dev.edde746.strings

/**
 * Unicode CLDR's cardinal plural rules and parent locales, from the plugin's copy of CLDR's JSON data
 * (`cldr/plurals.json`, `cldr/parentLocales.json`; Unicode License V3). Tags here are lower case with `-` separators.
 */
internal object Cldr {
    const val VERSION = "48"

    /** CLDR's root locale, the parent of every language and of the locales whose parent skips their language. */
    private const val ROOT = "und"

    /** The regions whose Chinese is likely Traditional; elsewhere it is likely Simplified. */
    val TRADITIONAL_CHINESE_REGIONS = listOf("tw", "hk", "mo")

    /** Language tag → category → condition, as written in CLDR (samples removed); `other` has none. */
    private val pluralRules: Map<String, Map<PluralCategory, String>> by lazy {
        val categories = PluralCategory.entries.associateBy { "pluralRule-count-${it.key}" }
        member(read("plurals.json"), "supplemental", "plurals-type-cardinal").members.mapKeys { it.key.lowercase() }
            .mapValues { (_, rules) ->
                (rules as JsonObject).members.entries.associate { (key, value) ->
                    categories.getValue(key) to (value as JsonString).value.substringBefore('@').trim()
                }
            }
    }

    /** Locale → its parent where that isn't the locale minus its last subtag (`pt-ao` → `pt-pt`, `zh-hant` → `und`). */
    val parents: Map<String, String> by lazy {
        member(read("parentLocales.json"), "supplemental", "parentLocales", "parentLocale").members
            .entries.associate { (child, parent) -> child.lowercase() to (parent as JsonString).value.lowercase() }
    }

    /** The locale the generated lookup files [tag] under: Chinese with its likely script (`zh-TW` → `zh-hant-tw`). */
    fun lookupKey(tag: String): String {
        val subtags = tag.lowercase().split('-').toMutableList()
        val next = subtags.getOrNull(1)
        if (subtags[0] == "zh" && !(next?.length == 4 && next.all { it in 'a'..'z' })) {
            subtags.add(1, if (next in TRADITIONAL_CHINESE_REGIONS) "hant" else "hans")
        }
        return subtags.joinToString("-")
    }

    /** [tag]'s parent locale, or null when the next one is the root. Private use subtags (`-x-…`) go together. */
    fun parent(tag: String): String? {
        parents[tag]?.let { return it.takeIf { it != ROOT } }
        val subtags = tag.split('-').toMutableList()
        subtags.removeAt(subtags.lastIndex)
        if (subtags.lastOrNull()?.length == 1) subtags.removeAt(subtags.lastIndex)
        return subtags.joinToString("-").ifEmpty { null }
    }

    /**
     * The integer plural rule of [tag]'s language: each category that some count takes (`other` left out: it is the
     * rest) → a Kotlin condition on `n`, the count's absolute value as a `Long`. Plural rules follow the tag's subtags
     * only (CLDR's plural data has no parent locales): `pt-PT` has its own, `pt-AO` has Portuguese's. Null when CLDR
     * has no rules for the language.
     */
    fun pluralRule(tag: String): Map<PluralCategory, String>? {
        var candidate = tag
        while (true) {
            pluralRules[candidate]?.let { rules ->
                return rules.mapNotNull { (category, condition) ->
                    if (category == PluralCategory.OTHER) return@mapNotNull null
                    PluralCondition.kotlin(condition)?.let { category to it }
                }.toMap()
            }
            candidate = candidate.substringBeforeLast('-', missingDelimiterValue = "").ifEmpty { return null }
        }
    }

    private fun read(name: String): JsonObject {
        val text = Cldr::class.java.getResourceAsStream("cldr/$name")?.use { it.readBytes().decodeToString() }
            ?: error("the plugin's CLDR data cldr/$name is missing")
        return Json.parse(text) as JsonObject
    }

    private fun member(json: JsonObject, vararg path: String): JsonObject =
        path.fold(json) { obj, key -> obj.members[key] as? JsonObject ?: error("CLDR data has no object $key") }
}

/**
 * A CLDR plural condition (`n % 10 = 2..4 and n % 100 != 12..14`) for integer counts, as Kotlin. For an integer, the
 * operands `n` and `i` are its absolute value and the fraction operands (`v`, `w`, `f`, `t`) and exponents (`c`, `e`)
 * are 0: relations on those are decided here, and a condition no integer meets has no Kotlin.
 */
internal object PluralCondition {
    private val TOKEN = Regex("\\s*(\\.\\.|!=|[=%,]|[a-z]+|\\d+)")

    /** Kotlin for [condition] over the `Long` `n`, or null when no integer meets it. */
    fun kotlin(condition: String): String? = when (val expression = Parser(condition).condition()) {
        is Expression.Constant -> if (expression.value) error("CLDR condition \"$condition\" holds for every integer") else null
        else -> expression.kotlin(top = true)
    }

    private sealed class Expression {
        class Constant(val value: Boolean) : Expression()
        class Relation(val operand: String, val equal: Boolean, val ranges: List<LongRange>) : Expression()
        class AllOf(val parts: List<Expression>) : Expression()
        class AnyOf(val parts: List<Expression>) : Expression()

        /** Kotlin for this; [top] leaves out the parentheses a part of a larger expression needs. */
        fun kotlin(top: Boolean = false): String = when (this) {
            is Constant -> error("constants are folded")
            is Relation -> ranges.joinToString(if (equal) " || " else " && ") { range ->
                when {
                    range.first == range.last -> "$operand ${if (equal) "==" else "!="} ${range.first}L"
                    else -> "$operand ${if (equal) "in" else "!in"} ${range.first}L..${range.last}L"
                }
            }.let { if (ranges.size > 1 && !top) "($it)" else it }
            is AllOf -> parts.joinToString(" && ") { it.kotlin() }.let { if (top) it else "($it)" }
            is AnyOf -> parts.joinToString(" || ") { it.kotlin() }.let { if (top) it else "($it)" }
        }
    }

    private class Parser(private val text: String) {
        private val tokens = TOKEN.findAll(text).map { it.groupValues[1] }.toList()
        private var i = 0

        init {
            check(TOKEN.findAll(text).sumOf { it.value.length } == text.length) { "CLDR condition \"$text\" has an unknown token" }
        }

        fun condition(): Expression {
            val result = or()
            check(i == tokens.size) { "CLDR condition \"$text\" has extra tokens" }
            return result
        }

        private fun or(): Expression = fold(separated("or") { and() }, Expression::AnyOf, absorbing = true)

        private fun and(): Expression = fold(separated("and") { relation() }, Expression::AllOf, absorbing = false)

        /** [parse] once, then again after each [separator]. */
        private fun separated(separator: String, parse: () -> Expression): List<Expression> {
            val parts = mutableListOf(parse())
            while (accept(separator)) parts += parse()
            return parts
        }

        /** Folds constants: an `or` ([absorbing] true) holds with any true part, an `and` fails with any false one. */
        private fun fold(parts: List<Expression>, join: (List<Expression>) -> Expression, absorbing: Boolean): Expression {
            if (parts.any { it is Expression.Constant && it.value == absorbing }) return Expression.Constant(absorbing)
            val rest = parts.filter { it !is Expression.Constant }
            return when (rest.size) {
                0 -> Expression.Constant(!absorbing)
                1 -> rest.single()
                else -> join(rest)
            }
        }

        private fun relation(): Expression {
            val operand = next()
            val modulus = if (accept("%")) next().toLong() else null
            val equal = when (next()) {
                "=" -> true
                "!=" -> false
                else -> error("CLDR condition \"$text\" has an unknown relation")
            }
            val ranges = mutableListOf<LongRange>()
            do {
                val first = next().toLong()
                ranges += first..(if (accept("..")) next().toLong() else first)
            } while (accept(","))
            return when (operand) {
                "n", "i" -> Expression.Relation(if (modulus == null) "n" else "n % ${modulus}L", equal, ranges)
                // A fraction or exponent operand: 0 for every integer.
                "v", "w", "f", "t", "c", "e" -> Expression.Constant(ranges.any { 0L in it } == equal)
                else -> error("CLDR condition \"$text\" has an unknown operand $operand")
            }
        }

        private fun next(): String = tokens.getOrNull(i++) ?: error("CLDR condition \"$text\" ends early")

        /** Takes the next token if it is [token]. */
        private fun accept(token: String): Boolean = (tokens.getOrNull(i) == token).also { if (it) i++ }
    }
}
