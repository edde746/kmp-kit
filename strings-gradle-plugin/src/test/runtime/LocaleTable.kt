package sample.strings

/** CLDR plural categories. */
enum class PluralCategory { ZERO, ONE, TWO, FEW, MANY, OTHER }

/**
 * The runtime the generated code calls, as small as the tests need: the selected tag, its chain (the tag, then the tag
 * without its last subtag, and so on; locales present only) and the integer plural rules of the fixture's languages.
 */
abstract class LocaleTable(private val tags: Array<String>) {
    var tag: String = tags[0]
        private set

    var chain: IntArray = IntArray(0)
        private set

    fun select(tag: String) {
        this.tag = tag
        val subtags = tag.replace('_', '-').split('-')
        chain = (subtags.size downTo 1)
            .map { n -> tags.indexOfFirst { it.equals(subtags.take(n).joinToString("-"), ignoreCase = true) } }
            .filter { it > 0 }
            .toIntArray()
    }

    fun plural(index: Int, n: Int): PluralCategory = when (tags[index].substringBefore('-')) {
        "ja" -> PluralCategory.OTHER
        "pl" -> when {
            n == 1 -> PluralCategory.ONE
            n % 10 in 2..4 && n % 100 !in 12..14 -> PluralCategory.FEW
            else -> PluralCategory.MANY
        }
        else -> if (n == 1) PluralCategory.ONE else PluralCategory.OTHER
    }
}
