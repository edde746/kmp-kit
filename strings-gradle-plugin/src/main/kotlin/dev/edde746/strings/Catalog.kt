package dev.edde746.strings

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/** One `<tag>.i18n.json` file. [name] is the path shown in messages. */
internal class StringsSource(val name: String, val fileName: String, val bytes: ByteArray)

/** Every problem found in the sources, one per line, each naming the file (with line) and the key. */
internal class StringsException(message: String) : Exception(message)

/** CLDR plural categories, in the order generated `when` branches list them. */
internal enum class PluralCategory {
    ZERO, ONE, TWO, FEW, MANY, OTHER;

    val key = name.lowercase()
}

internal sealed class Node(val line: Int) {
    class Group(val children: Map<String, Node>, line: Int) : Node(line)
    class Text(val template: Template, line: Int) : Node(line)
    class Plural(val forms: Map<PluralCategory, Template>, line: Int) : Node(line) {
        /** Every parameter but the count `n`, in order of first appearance across the forms as written. */
        val params: List<String> = forms.values.flatMap { it.params }.distinct() - COUNT
    }
}

internal class Template(val parts: List<Part>) {
    val params: List<String> = parts.filterIsInstance<Part.Param>().map { it.name }.distinct()

    sealed class Part {
        data class Literal(val text: String) : Part()
        data class Param(val name: String) : Part()
    }
}

internal class Locale(val tag: String, val source: String, val root: Node.Group)

/** The base locale first, then the translations sorted by tag. */
internal class Catalog(val locales: List<Locale>, val swiftNames: Boolean) {
    val base: Locale get() = locales.first()
}

/** A plural's count parameter: always `n: Int`, first. */
internal const val COUNT = "n"
internal const val SOURCE_SUFFIX = ".i18n.json"

/**
 * Swift's name for the accessor of [key] when the key itself would make a poor one: Swift keywords (backticks) and
 * `NSObject` member names, which the Objective-C export renames (`description_`) or Swift resolves to `NSObject`'s own
 * member (`copy()`). With [Catalog.swiftNames], the generated accessor keeps [key] as its Kotlin name and carries
 * `@ObjCName("<key>Text")`.
 */
internal fun swiftName(key: String): String? = if (key in SWIFT_RESERVED) "${key}Text" else null

private val SWIFT_RESERVED = setOf(
    // Swift keywords that a lower-case key could be.
    "associatedtype", "await", "case", "catch", "class", "default", "defer", "deinit", "do", "else", "enum", "extension",
    "fallthrough", "false", "fileprivate", "for", "func", "guard", "if", "import", "in", "init", "inout", "internal", "is",
    "let", "nil", "open", "operator", "precedencegroup", "private", "protocol", "public", "repeat", "rethrows", "return",
    "self", "static", "struct", "subscript", "super", "switch", "throw", "throws", "true", "try", "typealias", "var",
    "where", "while",
    // NSObject's members.
    "alloc", "autorelease", "copy", "dealloc", "debugDescription", "description", "hash", "isProxy", "mutableCopy", "new",
    "release", "retain", "retainCount", "superclass", "zone",
)

/**
 * Parses and validates string sources in slang's layout:
 * - nested objects are groups; parameters follow [Interpolation]. Slang's linked translations (`@:key`, `@:{key}`)
 *   aren't supported and fail rather than show as text;
 * - an object is a plural when it has any of the keys `zero`, `one`, `two`, `few`, `many`, or only `other`. An object
 *   holding `other` beside non-category keys is a group;
 * - keys and parameter names match [IDENTIFIER] and aren't Kotlin keywords, so they are Kotlin names as they stand and
 *   can't shadow the generated code's own references (the accessor object, `Locales`, `PluralCategory`, all upper case);
 * - with `swiftNames`, a key that would be a poor Swift name ([swiftName]: a Swift keyword or an `NSObject` member
 *   name) is read as `<key>Text` in Swift, so its group may not also hold a `<key>Text`;
 * - the base locale (English, say) defines every key and the shape. Other locales may omit keys and may leave strings
 *   empty (slang's `fallback_strategy: base_locale_empty_string`); both fall back to the base. They may not add keys,
 *   or change a key's shape or its parameters;
 * - a locale is a file `<tag>.i18n.json`; [TAG] is the language tags read: a 2-3 letter language, then subtags of 1-8
 *   letters or digits, `-` or `_` between them. Case is made canonical (`pt_br` is `pt-BR`); the subtags aren't checked
 *   against the registry;
 * - with a list of locales, only those files are read, and each must exist.
 */
internal object CatalogReader {
    private val CATEGORIES = PluralCategory.entries.associateBy { it.key }
    private val IDENTIFIER = Regex("[a-z][A-Za-z0-9_]*")
    private val TAG = Regex("[A-Za-z]{2,3}([-_][A-Za-z0-9]{1,8})*")
    private val LINK = Regex("@:(\\w|\\{\\w)")
    private const val TAG_RULE = "a language tag such as en, pt-BR or zh-Hant (2-3 letters, then subtags of 1-8 letters or digits)"

    /** Kotlin's hard keywords: not usable as names (properties, parameters, package segments) without backticks. */
    val KEYWORDS = setOf(
        "as", "break", "class", "continue", "do", "else", "false", "for", "fun", "if", "in", "interface", "is", "null",
        "object", "package", "return", "super", "this", "throw", "true", "try", "typealias", "typeof", "val", "var",
        "when", "while",
    )

    /** Top-level keys that would clash with members of the generated accessor object. */
    private val RESERVED_TOP_LEVEL = setOf("locale")

    /** Reads [sources] with [base] as the base locale; a non-empty [locales] names the tags to read, the rest are skipped. */
    fun read(
        sources: List<StringsSource>,
        base: String,
        locales: List<String> = emptyList(),
        interpolation: Interpolation = Interpolation.BRACES,
        swiftNames: Boolean = true,
    ): Catalog {
        val baseTag = canonicalTag(base) ?: throw StringsException("base locale \"$base\" is not $TAG_RULE")
        val wanted = locales.map { canonicalTag(it) ?: throw StringsException("locale \"$it\" is not $TAG_RULE") }.toSet()
        return Reading(baseTag, wanted, interpolation, swiftNames).read(sources)
    }

    /** Canonical BCP 47 case (`zh-Hant`, `pt-BR`, `es-419`), or null if [raw] isn't a language tag. */
    private fun canonicalTag(raw: String): String? {
        if (!TAG.matches(raw)) return null
        return raw.split('-', '_').mapIndexed { index, part ->
            when {
                index == 0 -> part.lowercase()
                part.length == 4 && part.all { it.isLetter() } -> part.lowercase().replaceFirstChar { it.uppercase() }
                part.length == 2 && part.all { it.isLetter() } || part.length == 3 && part.all { it.isDigit() } -> part.uppercase()
                else -> part.lowercase()
            }
        }.joinToString("-")
    }

    /** [wanted]: the tags to read, the base among them; empty reads every file. */
    private class Reading(
        private val baseTag: String,
        private val wanted: Set<String>,
        private val interpolation: Interpolation,
        private val swiftNames: Boolean,
    ) {
        private val errors = mutableListOf<String>()
        private val baseFile = "$baseTag$SOURCE_SUFFIX"

        fun read(sources: List<StringsSource>): Catalog {
            val parsed = LinkedHashMap<String, Pair<StringsSource, JsonObject>>()
            for (source in sources.sortedBy { it.fileName }) {
                val tag = canonicalTag(source.fileName.removeSuffix(SOURCE_SUFFIX))
                if (tag == null) {
                    errors += "${source.name}: file name must be <language tag>$SOURCE_SUFFIX, with $TAG_RULE"
                    continue
                }
                if (wanted.isNotEmpty() && tag != baseTag && tag !in wanted) continue
                val earlier = parsed[tag]
                if (earlier != null) {
                    errors += "${source.name}: locale $tag is already defined by ${earlier.first.name}"
                    continue
                }
                val json = try {
                    Json.parse(decodeUtf8(source.bytes))
                } catch (e: CharacterCodingException) {
                    errors += "${source.name}: invalid JSON: not UTF-8"
                    continue
                } catch (e: JsonSyntaxException) {
                    errors += "${source.name}:${e.line}:${e.column}: invalid JSON: ${e.message}"
                    continue
                }
                if (json !is JsonObject) {
                    errors += "${source.name}:${json.line}: the top level must be an object, found ${kind(json)}"
                    continue
                }
                parsed[tag] = source to json
            }

            for (tag in wanted - parsed.keys - baseTag) {
                if (sources.none { canonicalTag(it.fileName.removeSuffix(SOURCE_SUFFIX)) == tag }) {
                    errors += "no $tag$SOURCE_SUFFIX among ${sources.map { it.name }}: the locale is listed"
                }
            }
            val (baseSource, baseJson) = parsed[baseTag] ?: run {
                if (sources.none { it.fileName == baseFile }) {
                    errors += "no $baseFile among ${sources.map { it.name }}: $baseTag is the base locale and defines every string"
                }
                throw StringsException(errors.joinToString("\n"))
            }
            val fileErrors = errors.size
            val base = Locale(baseTag, baseSource.name, baseGroup(baseSource.name, baseJson, path = ""))
            // Translations are checked against a valid base shape only; otherwise every base error would echo.
            if (errors.size > fileErrors) throw StringsException(errors.joinToString("\n"))
            val translations = parsed.filterKeys { it != baseTag }.toSortedMap().map { (tag, value) ->
                val (source, json) = value
                Locale(tag, source.name, translatedGroup(source.name, json, base.root, path = ""))
            }
            if (errors.isNotEmpty()) throw StringsException(errors.joinToString("\n"))
            return Catalog(listOf(base) + translations, swiftNames)
        }

        private fun baseGroup(file: String, json: JsonObject, path: String): Node.Group {
            val children = LinkedHashMap<String, Node>()
            for ((key, value) in json.members) {
                val keyPath = join(path, key)
                when {
                    !IDENTIFIER.matches(key) || key in KEYWORDS ->
                        errors += "$file:${value.line}: $keyPath: key must match ${IDENTIFIER.pattern} and not be a Kotlin keyword"
                    swiftNames && swiftName(key)?.let { it in json.members } == true ->
                        errors += "$file:${value.line}: $keyPath: Swift reads it as ${swiftName(key)}, a key of the same group; rename one of them"
                    path.isEmpty() && key in RESERVED_TOP_LEVEL ->
                        errors += "$file:${value.line}: $keyPath: reserved at the top level (the accessor object's own $key)"
                }
                children[key] = when (value) {
                    is JsonString -> Node.Text(template(file, keyPath, value), value.line)
                    is JsonObject -> if (isPlural(value)) plural(file, keyPath, value, dropEmpty = false) else baseGroup(file, value, keyPath)
                    is JsonOther -> {
                        errors += "$file:${value.line}: $keyPath: expected a string or an object, found ${value.kind}"
                        null
                    }
                } ?: continue
            }
            return Node.Group(children, json.line)
        }

        /** Reads a translation in the shape of [base]; returns only the keys it translates (non-empty). */
        private fun translatedGroup(file: String, json: JsonObject, base: Node.Group, path: String): Node.Group {
            val children = LinkedHashMap<String, Node>()
            for ((key, value) in json.members) {
                val keyPath = join(path, key)
                val where = "$file:${value.line}: $keyPath"
                val node = when (val original = base.children[key]) {
                    null -> {
                        errors += "$where: not in $baseFile (every key must exist in the base locale)"
                        null
                    }
                    is Node.Group ->
                        if (value is JsonObject) translatedGroup(file, value, original, keyPath).takeIf { it.children.isNotEmpty() }
                        else mismatch(where, "a group", value)
                    is Node.Text -> when {
                        value !is JsonString -> mismatch(where, "a string", value)
                        value.value.isEmpty() -> null
                        else -> Node.Text(template(file, keyPath, value), value.line).also {
                            checkParams(where, it.template.params, original.template.params)
                        }
                    }
                    is Node.Plural ->
                        if (value !is JsonObject) mismatch(where, "a plural object", value)
                        else plural(file, keyPath, value, dropEmpty = true)?.also { checkParams(where, it.params, original.params) }
                }
                if (node != null) children[key] = node
            }
            return Node.Group(children, json.line)
        }

        /** Null when the plural is invalid (reported) or, with [dropEmpty], has no non-empty form. */
        private fun plural(file: String, path: String, json: JsonObject, dropEmpty: Boolean): Node.Plural? {
            val forms = LinkedHashMap<PluralCategory, Template>()
            var valid = true
            for ((key, value) in json.members) {
                val category = CATEGORIES[key]
                when {
                    category == null -> {
                        errors += "$file:${value.line}: $path: unknown plural category \"$key\" (allowed: ${CATEGORIES.keys.joinToString()})"
                        valid = false
                    }
                    value !is JsonString -> {
                        errors += "$file:${value.line}: $path.$key: a plural form must be a string, found ${kind(value)}"
                        valid = false
                    }
                    dropEmpty && value.value.isEmpty() -> {}
                    else -> forms[category] = template(file, "$path.$key", value)
                }
            }
            if (!valid) return null
            if (dropEmpty && forms.isEmpty()) return null
            if (PluralCategory.OTHER !in forms) {
                errors += "$file:${json.line}: $path: plural has no \"other\" form"
                return null
            }
            return Node.Plural(forms, json.line)
        }

        private fun template(file: String, path: String, json: JsonString): Template {
            val text = json.value
            val where = "$file:${json.line}: $path"
            LINK.find(text)?.let {
                errors += "$where: linked translation \"${it.value}…\" isn't supported: write the text out"
                return Template(emptyList())
            }
            val dart = interpolation == Interpolation.DART
            val parts = mutableListOf<Template.Part>()
            val literal = StringBuilder()
            fun param(name: String?, shown: String): Boolean {
                if (name == null || !IDENTIFIER.matches(name) || name in KEYWORDS) {
                    val syntax = if (dart) "\${name} or \$name" else "\${name}"
                    errors += "$where: malformed parameter \"$shown\": use $syntax with a name matching ${IDENTIFIER.pattern}, not a Kotlin keyword"
                    return false
                }
                if (literal.isNotEmpty()) parts += Template.Part.Literal(literal.toString()).also { literal.clear() }
                parts += Template.Part.Param(name)
                return true
            }
            var i = 0
            while (i < text.length) {
                val next = text.getOrNull(i + 1)
                when {
                    dart && text[i] == '\\' -> {
                        if (next != '$') {
                            errors += "$where: a backslash may only escape \$ (\\\$ is a literal \$); slang reads any other as a Dart string escape"
                            return Template(emptyList())
                        }
                        literal.append('$')
                        i += 2
                    }
                    text[i] == '$' && next == '{' -> {
                        val end = text.indexOf('}', i + 2)
                        val shown = if (end < 0) text.substring(i) else text.substring(i, end + 1)
                        if (!param(if (end < 0) null else text.substring(i + 2, end), shown)) return Template(emptyList())
                        i = end + 1
                    }
                    dart && text[i] == '$' && next != null && next.isWordChar() -> {
                        var end = i + 1
                        while (end < text.length && text[end].isWordChar()) end++
                        val name = text.substring(i + 1, end)
                        if (!param(name, "\$$name")) return Template(emptyList())
                        i = end
                    }
                    else -> literal.append(text[i++])
                }
            }
            if (literal.isNotEmpty()) parts += Template.Part.Literal(literal.toString())
            return Template(parts)
        }

        /** A character of a `$name` parameter: what Dart's `\w` matches. */
        private fun Char.isWordChar() = this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9' || this == '_'

        private fun checkParams(where: String, translated: List<String>, original: List<String>) {
            if (translated.toSet() != original.toSet()) {
                errors += "$where: parameters ${translated.sorted().braced()} differ from $baseFile ${original.sorted().braced()}"
            }
        }

        private fun mismatch(where: String, expected: String, found: JsonValue): Node? {
            errors += "$where: expected $expected as in $baseFile, found ${kind(found)}"
            return null
        }
    }

    private fun isPlural(json: JsonObject): Boolean {
        val keys = json.members.keys
        return keys.any { it != PluralCategory.OTHER.key && it in CATEGORIES } || keys == setOf(PluralCategory.OTHER.key)
    }

    private fun kind(json: JsonValue) = when (json) {
        is JsonString -> "a string"
        is JsonObject -> "an object"
        is JsonOther -> json.kind
    }

    private fun join(path: String, key: String) = if (path.isEmpty()) key else "$path.$key"

    private fun List<String>.braced() = joinToString(", ", "{", "}")

    private fun decodeUtf8(bytes: ByteArray): String = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes))
        .toString()
}
