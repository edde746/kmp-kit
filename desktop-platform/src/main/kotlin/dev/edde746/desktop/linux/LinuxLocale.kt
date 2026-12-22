package dev.edde746.desktop.linux

import java.util.Locale

/** The user's languages on Linux. */
public object LinuxLocale {
    /**
     * The system's languages as gettext takes them from [env], as BCP 47 tags, most preferred first: `LANGUAGE`'s list
     * (`en_US:es`, or `sr@latin`, read as `sr-Latn`; KDE Plasma writes the user's language list there), which gettext
     * ignores while the messages locale (`LC_ALL`, else `LC_MESSAGES`, else `LANG`) is C or POSIX; else [default], the
     * JVM's locale, which holds one language.
     */
    public fun preferredLanguages(env: Map<String, String> = System.getenv(), default: Locale = Locale.getDefault()): List<String> {
        val messages = listOf("LC_ALL", "LC_MESSAGES", "LANG").firstNotNullOfOrNull { env[it]?.takeIf(String::isNotEmpty) }.orEmpty()
        val list = env["LANGUAGE"].orEmpty().split(':').map(::tag).filter { it.isNotEmpty() }
        return if (list.isEmpty() || messages.substringBefore('.') in setOf("", "C", "POSIX")) listOf(default.toLanguageTag()) else list
    }

    /** The tag of the locale [name] (`language[_territory][.codeset][@modifier]`): of the modifiers only a script counts. */
    private fun tag(name: String): String {
        val (language, territory) = name.substringBefore('@').substringBefore('.').split('_', limit = 2).let { it[0] to it.getOrNull(1) }
        return listOfNotNull(language, SCRIPTS[name.substringAfter('@', "")], territory).joinToString("-")
    }

    /** The scripts glibc's locales name as a modifier. */
    private val SCRIPTS = mapOf("latin" to "Latn", "cyrillic" to "Cyrl", "devanagari" to "Deva")
}
