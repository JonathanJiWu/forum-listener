package app.forumlistener.digest.speech

import app.forumlistener.digest.isPySpace
import java.math.BigInteger
import java.text.Normalizer
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

// The pieces of Python's behaviour that listener/tts/speech.py depends on, for the port in this package.
// See android/digest/README.md ("Porting rules") for the general rules; this file adds what the speech
// rules need beyond them.

/**
 * Compiles a pattern ported from Python's `re`.
 *
 * - UNIX_LINES: `.`, `^` and `$` treat only "\n" as a line end, as Python does (Java also stops at "\r",
 *   U+0085, U+2028 and U+2029).
 * - [CODE_POINT_GUARD] is appended: a lookahead that always succeeds but holds a literal supplementary
 *   character. Its presence makes the JVM's engine step over surrogate pairs as whole characters, both
 *   when it looks for the next match and inside lookbehinds; without it `(?<=[W])` does not see a letter
 *   such as 𝑥 (U+1D465) before the cursor, and Python does. Android's ICU engine works by code point
 *   anyway, and the guard changes nothing there.
 *
 * Patterns use no case-insensitive flags: words that Python matches with IGNORECASE are spelled out with
 * [ci], so that the JVM and ICU (whose case folding differs from Python's) match exactly what Python does.
 */
internal fun pyRegex(pattern: String, vararg options: RegexOption): Regex =
    Regex(pattern + CODE_POINT_GUARD, setOf(RegexOption.UNIX_LINES, *options))

/** See [pyRegex]. U+1D7CE (MATHEMATICAL BOLD DIGIT ZERO). */
internal const val CODE_POINT_GUARD = "(?=𝟎|)"

/**
 * A word as Python's `re.IGNORECASE` matches it, as a pattern: each ASCII letter becomes a class of its two
 * cases, plus the non-ASCII letters Python also accepts (İ and ı for i, ſ for s, the Kelvin sign for k).
 */
internal fun ci(word: String): String = buildString {
    for (c in word) {
        val lower = c.lowercaseChar()
        require(lower in 'a'..'z') { "ci() takes ASCII letters, got '$c'" }
        append('[').append(lower.uppercaseChar()).append(lower)
        when (lower) {
            'i' -> append("İı")
            'k' -> append("K")
            's' -> append("ſ")
        }
        append(']')
    }
}

/** Python's `re.sub(pattern, literal, text)`: [literal] is used as it is (no group references). */
internal fun Regex.sub(text: String, literal: String): String = replace(text) { literal }

/**
 * `re.match(pattern, text[start:])`: the pattern must match at [start], and it sees only the text from
 * [start] on (lookbehinds and `^` work as on the slice).
 */
internal fun matchPrefix(regex: Regex, text: CharSequence, start: Int): Boolean =
    regex.toPattern().matcher(text).region(start, text.length).lookingAt()

/** `not text[start:].strip()`: only whitespace (or nothing) from [start] on. */
internal fun isBlankFrom(text: CharSequence, start: Int): Boolean {
    for (i in start until text.length) if (!isPySpace(text[i])) return false
    return true
}

internal fun cpString(cp: Int): String = String(Character.toChars(cp))

/** The code points of [text] (Python iterates strings by code point). */
internal inline fun forEachCodePoint(text: CharSequence, action: (Int) -> Unit) {
    var i = 0
    while (i < text.length) {
        val cp = Character.codePointAt(text, i)
        action(cp)
        i += Character.charCount(cp)
    }
}

/** UTF-16 index of the code point [count] code points before [index] (clamped at 0). */
internal fun stepBackCodePoints(text: CharSequence, index: Int, count: Int): Int {
    var i = index
    repeat(count) {
        if (i <= 0) return 0
        i -= if (i >= 2 && Character.isLowSurrogate(text[i - 1]) && Character.isHighSurrogate(text[i - 2])) 2 else 1
    }
    return i
}

/** The last code point of [text], as a string ("" for ""): Python's `text[-1:]`. */
internal fun lastCodePoint(text: String): String =
    if (text.isEmpty()) "" else cpString(text.codePointBefore(text.length))

/** The first code point of [text], as a string ("" for ""): Python's `text[:1]`. */
internal fun firstCodePoint(text: String): String =
    if (text.isEmpty()) "" else cpString(text.codePointAt(0))

// ------------------------------------------------------------------ categories
private val CATEGORY_CODES: Array<String> = Array(31) { "Cn" }.also {
    it[Character.UPPERCASE_LETTER.toInt()] = "Lu"
    it[Character.LOWERCASE_LETTER.toInt()] = "Ll"
    it[Character.TITLECASE_LETTER.toInt()] = "Lt"
    it[Character.MODIFIER_LETTER.toInt()] = "Lm"
    it[Character.OTHER_LETTER.toInt()] = "Lo"
    it[Character.NON_SPACING_MARK.toInt()] = "Mn"
    it[Character.ENCLOSING_MARK.toInt()] = "Me"
    it[Character.COMBINING_SPACING_MARK.toInt()] = "Mc"
    it[Character.DECIMAL_DIGIT_NUMBER.toInt()] = "Nd"
    it[Character.LETTER_NUMBER.toInt()] = "Nl"
    it[Character.OTHER_NUMBER.toInt()] = "No"
    it[Character.SPACE_SEPARATOR.toInt()] = "Zs"
    it[Character.LINE_SEPARATOR.toInt()] = "Zl"
    it[Character.PARAGRAPH_SEPARATOR.toInt()] = "Zp"
    it[Character.CONTROL.toInt()] = "Cc"
    it[Character.FORMAT.toInt()] = "Cf"
    it[Character.PRIVATE_USE.toInt()] = "Co"
    it[Character.SURROGATE.toInt()] = "Cs"
    it[Character.DASH_PUNCTUATION.toInt()] = "Pd"
    it[Character.START_PUNCTUATION.toInt()] = "Ps"
    it[Character.END_PUNCTUATION.toInt()] = "Pe"
    it[Character.CONNECTOR_PUNCTUATION.toInt()] = "Pc"
    it[Character.OTHER_PUNCTUATION.toInt()] = "Po"
    it[Character.MATH_SYMBOL.toInt()] = "Sm"
    it[Character.CURRENCY_SYMBOL.toInt()] = "Sc"
    it[Character.MODIFIER_SYMBOL.toInt()] = "Sk"
    it[Character.OTHER_SYMBOL.toInt()] = "So"
    it[Character.INITIAL_QUOTE_PUNCTUATION.toInt()] = "Pi"
    it[Character.FINAL_QUOTE_PUNCTUATION.toInt()] = "Pf"
}

/** unicodedata.category(): the two-letter general category ("Lu", "Nd", "So", "Cn", …). */
internal fun pyCategory(cp: Int): String = CATEGORY_CODES[Character.getType(cp)]

private val NOT_PRINTABLE = setOf("Cc", "Cf", "Cs", "Co", "Cn", "Zl", "Zp", "Zs")

/** repr() of a str, as error messages quote values with `!r`. */
internal fun pyStrRepr(text: String): String {
    val quote = if ('\'' in text && '"' !in text) '"' else '\''
    val out = StringBuilder().append(quote)
    fun hex(cp: Int, digits: Int) = cp.toString(16).padStart(digits, '0')
    forEachCodePoint(text) { cp ->
        when {
            cp == quote.code || cp == '\\'.code -> out.append('\\').appendCodePoint(cp)
            cp == '\t'.code -> out.append("\\t")
            cp == '\n'.code -> out.append("\\n")
            cp == '\r'.code -> out.append("\\r")
            cp < 0x20 || cp == 0x7f -> out.append("\\x").append(hex(cp, 2))
            cp < 0x7f || pyCategory(cp) !in NOT_PRINTABLE -> out.appendCodePoint(cp)
            cp <= 0xff -> out.append("\\x").append(hex(cp, 2))
            cp <= 0xffff -> out.append("\\u").append(hex(cp, 4))
            else -> out.append("\\U").append(hex(cp, 8))
        }
    }
    return out.append(quote).toString()
}

/**
 * str.isalnum() for one code point. Python's definition (alpha, decimal, digit or numeric) selects exactly
 * the L and N categories (checked against the whole of Unicode by the parity tests).
 */
internal fun pyIsAlnum(cp: Int): Boolean {
    val cat = pyCategory(cp)
    return cat[0] == 'L' || cat[0] == 'N'
}

/** str.isspace() for one code point (all of Python's whitespace is in the BMP). */
internal fun pyIsSpace(cp: Int): Boolean = cp <= 0xFFFF && isPySpace(cp.toChar())

/** str.isdigit() for the strings the rules produce: non-empty and every code point a decimal digit. */
internal fun pyIsDigits(text: String): Boolean {
    if (text.isEmpty()) return false
    forEachCodePoint(text) { if (Character.getType(it) != Character.DECIMAL_DIGIT_NUMBER.toInt()) return false }
    return true
}

/**
 * str.isupper(). Python's "uppercase" and "lowercase" are the Unicode Uppercase and Lowercase properties
 * (Lu/Ll plus Other_Uppercase/Other_Lowercase), which is what Character.isUpperCase/isLowerCase test.
 */
internal fun pyIsUpper(text: String): Boolean {
    if (text.isNotEmpty() && Character.charCount(text.codePointAt(0)) == text.length) {
        return Character.isUpperCase(text.codePointAt(0))  // CPython's shortcut for one character
    }
    var cased = false
    forEachCodePoint(text) {
        if (Character.isLowerCase(it) || Character.isTitleCase(it)) return false
        if (Character.isUpperCase(it)) cased = true
    }
    return cased
}

/** str.islower(). */
internal fun pyIsLower(text: String): Boolean {
    if (text.isNotEmpty() && Character.charCount(text.codePointAt(0)) == text.length) {
        return Character.isLowerCase(text.codePointAt(0))
    }
    var cased = false
    forEachCodePoint(text) {
        if (Character.isUpperCase(it) || Character.isTitleCase(it)) return false
        if (Character.isLowerCase(it)) cased = true
    }
    return cased
}

internal fun pyIsCased(cp: Int): Boolean =
    Character.isLowerCase(cp) || Character.isUpperCase(cp) || Character.isTitleCase(cp)

/**
 * str.lower(): full mappings ("İ" is "i̇"), and a capital sigma becomes final "ς" by CPython's rule (see
 * [isFinalSigma]; the JVM decides by word boundaries instead, which differs around punctuation).
 */
internal fun pyLower(text: String): String {
    if (text.indexOf('\u03A3') < 0) return text.lowercase(Locale.ROOT)  // nothing else depends on context
    val out = StringBuilder(text.length)
    var i = 0
    while (i < text.length) {
        val cp = text.codePointAt(i)
        out.append(lowerAt(text, i, cp))
        i += Character.charCount(cp)
    }
    return out.toString()
}

private fun lowerAt(text: String, index: Int, cp: Int): String = when (cp) {
    0x3A3 -> if (isFinalSigma(text, index)) "ς" else "σ"
    else -> cpString(cp).lowercase(Locale.ROOT)
}

/**
 * CPython's handle_capital_sigma(): the capital sigma at [index] is final when a cased letter comes before
 * it and none after it, skipping case-ignorable code points both ways.
 */
private fun isFinalSigma(text: String, index: Int): Boolean {
    var j = index
    var before = -1
    while (j > 0) {
        val cp = text.codePointBefore(j)
        j -= Character.charCount(cp)
        if (!pyIsCaseIgnorable(cp)) {
            before = cp
            break
        }
    }
    if (before < 0 || !pyIsCased(before)) return false
    j = index + 1
    while (j < text.length) {
        val cp = text.codePointAt(j)
        if (!pyIsCaseIgnorable(cp)) return !pyIsCased(cp)
        j += Character.charCount(cp)
    }
    return true
}

private val CASE_IGNORABLE_TYPES: Set<Int> = setOf(
    Character.NON_SPACING_MARK, Character.ENCLOSING_MARK, Character.FORMAT, Character.MODIFIER_LETTER,
    Character.MODIFIER_SYMBOL,
).map { it.toInt() }.toSet()

/** Unicode's Case_Ignorable: marks, format characters, modifiers and a few word-internal punctuation marks. */
internal fun pyIsCaseIgnorable(cp: Int): Boolean =
    Character.getType(cp) in CASE_IGNORABLE_TYPES || cp in caseData.ignorable

/** str.upper() (full mappings: "ß" is "SS"). */
internal fun pyUpper(text: String): String = text.uppercase(Locale.ROOT)

/** int() of a string of decimal digits (any script, any length). */
internal fun pyInt(digits: String): BigInteger {
    var value = BigInteger.ZERO
    forEachCodePoint(digits) {
        val d = Character.digit(it, 10)
        require(d >= 0) { "not a decimal digit: U+%04X".format(it) }
        value = value.multiply(BigInteger.TEN).add(BigInteger.valueOf(d.toLong()))
    }
    return value
}

/** str.translate() with a table of code point → replacement (null deletes the character). */
internal fun pyTranslate(text: String, table: Map<Int, String?>): String {
    val out = StringBuilder(text.length)
    forEachCodePoint(text) { cp ->
        if (table.containsKey(cp)) table[cp]?.let(out::append) else out.appendCodePoint(cp)
    }
    return out.toString()
}

internal fun nfc(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFC)

internal fun nfkc(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKC)

internal fun nfkd(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKD)

// ----------------------------------------------------------- case mappings
/**
 * Python's full case mappings where they differ from the JVM's per-character ones: str.casefold() (ß → ss,
 * ς → σ, Cherokee small letters → capitals, …) and str.title() for one character (ß → Ss, ﬁ → Fi, …), and
 * the Case_Ignorable code points outside the categories Mn, Me, Cf, Lm and Sk (' . : · ’ …).
 * Generated from Python's Unicode data by tools/parity_speech.py (case_exceptions.json).
 */
private class CaseData(val casefold: Map<Int, String>, val title: Map<Int, String>, val ignorable: Set<Int>)

private val caseData: CaseData by lazy {
    val data = Json.parseToJsonElement(speechResource("case_exceptions.json")) as JsonObject
    fun table(key: String): Map<Int, String> =
        (data.getValue(key) as JsonObject).entries.associate { (k, v) -> k.toInt() to v.jsonPrimitive.content }
    val ignorable = (data.getValue("case_ignorable") as JsonArray).map { it.jsonPrimitive.content.toInt() }.toSet()
    CaseData(table("casefold"), table("title"), ignorable)
}

/** str.casefold(). */
internal fun pyCasefold(text: String): String {
    val folds = caseData.casefold
    val out = StringBuilder(text.length)
    forEachCodePoint(text) { cp -> folds[cp]?.let(out::append) ?: out.appendCodePoint(Character.toLowerCase(cp)) }
    return out.toString()
}

/**
 * str.title(): a character after a cased one is lower-cased (a capital sigma by its context, as in
 * [pyLower]), any other is title-cased.
 */
internal fun pyTitle(text: String): String {
    val titles = caseData.title
    val out = StringBuilder(text.length)
    var previousIsCased = false
    var i = 0
    while (i < text.length) {
        val cp = text.codePointAt(i)
        if (previousIsCased) {
            out.append(lowerAt(text, i, cp))
        } else {
            titles[cp]?.let(out::append) ?: out.appendCodePoint(Character.toTitleCase(cp))
        }
        previousIsCased = pyIsCased(cp)
        i += Character.charCount(cp)
    }
    return out.toString()
}

// ----------------------------------------------------------------- resources
private object SpeechResources

/** A text file shipped with this package (src/main/resources/app/forumlistener/digest/speech/). */
internal fun speechResource(name: String): String {
    val path = "app/forumlistener/digest/speech/$name"
    val stream = SpeechResources::class.java.classLoader.getResourceAsStream(path)
        ?: error("Missing resource $path")
    return stream.use { it.readBytes().decodeToString() }
}
