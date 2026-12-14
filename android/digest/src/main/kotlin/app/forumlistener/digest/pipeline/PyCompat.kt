package app.forumlistener.digest.pipeline

import app.forumlistener.digest.S
import app.forumlistener.digest.pyFixed
import app.forumlistener.digest.pySplit
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.util.Locale

// More of Python's behaviour that the pipeline relies on (see the porting rules in Util.kt).

/** " ".join(text.split()). */
internal fun joinWords(text: String?): String = pySplit(text ?: "").joinToString(" ")

/** html.escape(text, quote=True). */
fun htmlEscape(text: String, quote: Boolean = true): String {
    if (text.none { it == '&' || it == '<' || it == '>' || it == '"' || it == '\'' }) return text
    val out = StringBuilder(text.length + 16)
    for (c in text) {
        when (c) {
            '&' -> out.append("&amp;")
            '<' -> out.append("&lt;")
            '>' -> out.append("&gt;")
            '"' -> if (quote) out.append("&quot;") else out.append(c)
            '\'' -> if (quote) out.append("&#x27;") else out.append(c)
            else -> out.append(c)
        }
    }
    return out.toString()
}

/** repr() of a str (or None), as Python writes it in messages like f"{cid!r}". */
internal fun pyRepr(text: String?): String {
    if (text == null) return "None"
    val quote = if (text.contains('\'') && !text.contains('"')) '"' else '\''
    val out = StringBuilder(text.length + 2).append(quote)
    var i = 0
    while (i < text.length) {
        val cp = text.codePointAt(i)
        i += Character.charCount(cp)
        when {
            cp == quote.code -> out.append('\\').append(quote)
            cp == '\\'.code -> out.append("\\\\")
            cp == '\t'.code -> out.append("\\t")
            cp == '\n'.code -> out.append("\\n")
            cp == '\r'.code -> out.append("\\r")
            !isPrintable(cp) -> when {
                cp < 0x100 -> out.append("\\x%02x".format(cp))
                cp < 0x10000 -> out.append("\\u%04x".format(cp))
                else -> out.append("\\U%08x".format(cp))
            }
            else -> out.appendCodePoint(cp)
        }
    }
    return out.append(quote).toString()
}

/** str.isprintable() for one code point. */
private fun isPrintable(cp: Int): Boolean {
    if (cp == ' '.code) return true
    return when (Character.getType(cp).toByte()) {
        Character.CONTROL, Character.FORMAT, Character.SURROGATE, Character.PRIVATE_USE, Character.UNASSIGNED,
        Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR, Character.SPACE_SEPARATOR -> false
        else -> true
    }
}

/** Compares floats as Python does: -0.0 == 0.0 (Double.compareTo orders them). */
internal fun pyCompare(a: Double, b: Double): Int = if (a < b) -1 else if (a > b) 1 else 0

/** sum() of floats: CPython (3.12+) adds them with Neumaier's compensated summation. */
internal fun pySum(values: Iterable<Double>): Double {
    val iterator = values.iterator()
    if (!iterator.hasNext()) return 0.0
    var total = 0.0 + iterator.next()
    var c = 0.0
    while (iterator.hasNext()) {
        val x = iterator.next()
        val t = total + x
        c += if (Math.abs(total) >= Math.abs(x)) (total - t) + x else (x - t) + total
        total = t
    }
    if (c != 0.0 && c.isFinite()) total += c
    return total
}

/** f"{value:g}": six significant digits, trailing zeros dropped, exponent outside 1e-4 .. 1e6. */
internal fun pyFormatG(value: Double): String {
    if (value.isNaN()) return "nan"
    if (value.isInfinite()) return if (value > 0) "inf" else "-inf"
    if (value == 0.0) return if (1.0 / value < 0) "-0" else "0"
    val negative = value < 0
    val rounded = BigDecimal(Math.abs(value)).round(MathContext(6, RoundingMode.HALF_EVEN))
    val exponent = rounded.precision() - rounded.scale() - 1
    val body = if (exponent < -4 || exponent >= 6) {
        val digits = rounded.unscaledValue().toString().trimEnd('0').ifEmpty { "0" }
        val mantissa = if (digits.length > 1) digits[0] + "." + digits.substring(1) else digits
        mantissa + "e" + (if (exponent < 0) "-" else "+") + Math.abs(exponent).toString().padStart(2, '0')
    } else {
        val text = rounded.setScale(maxOf(0, 5 - exponent), RoundingMode.HALF_EVEN).toPlainString()
        if (text.contains('.')) text.trimEnd('0').trimEnd('.') else text
    }
    return if (negative) "-$body" else body
}

/** f"{value:.0%}". */
internal fun pyPercent0(value: Double): String = pyFixed(value * 100.0, 0) + "%"

/** str.isdigit() (Unicode decimal digits; enough for the ids this is used on). */
internal fun pyIsDigits(text: String): Boolean =
    text.isNotEmpty() && text.codePoints().allMatch { Character.getType(it) == Character.DECIMAL_DIGIT_NUMBER.toInt() }

/** int(text) for a str.isdigit() string. */
internal fun pyDigitsToInt(text: String): Int {
    var n = 0
    text.codePoints().forEach { n = n * 10 + Character.digit(it, 10) }
    return n
}

/** float(text) for digits, "." and Unicode decimal digits (which Python's float() accepts). */
internal fun pyFloat(text: String): Double? {
    val ascii = StringBuilder(text.length)
    text.codePoints().forEach { cp ->
        val digit = if (Character.getType(cp) == Character.DECIMAL_DIGIT_NUMBER.toInt()) Character.digit(cp, 10) else -1
        if (digit >= 0) ascii.append(('0' + digit)) else ascii.appendCodePoint(cp)
    }
    return ascii.toString().toDoubleOrNull()
}

/** str.lower() / str.upper(). */
internal fun pyLower(text: String): String = text.lowercase(Locale.ROOT)

internal fun pyUpper(text: String): String = text.uppercase(Locale.ROOT)

/** str.capitalize(): the first character in title case, the rest in lower case. */
internal fun pyCapitalize(text: String): String {
    if (text.isEmpty()) return text
    val first = text.codePointAt(0)
    val rest = text.substring(Character.charCount(first))
    val head = when (first) {
        0xDF -> "Ss" // ß has no single-character title case
        else -> String(Character.toChars(Character.toTitleCase(first)))
    }
    return head + pyLower(rest)
}

/** str.islower(): at least one cased character and no upper- or title-case ones. */
internal fun pyIsLower(text: String): Boolean {
    var cased = false
    var i = 0
    while (i < text.length) {
        val cp = text.codePointAt(i)
        i += Character.charCount(cp)
        if (Character.isUpperCase(cp) || Character.isTitleCase(cp)) return false
        if (Character.isLowerCase(cp)) cased = true
    }
    return cased
}

/** re.match: a match that starts at the beginning (not necessarily to the end). */
internal fun Regex.pyMatch(text: String): MatchResult? = matchAt(text, 0)

/** Python's `$` (without re.M): the end, or just before a final "\n". */
internal const val PY_END = "(?=\\n?\\z)"

/** Python's `\s` as a class, and `\S`. */
internal const val NS = "[^$S]"

/** The text of the code-point range [start, end) of [text] (a stored span). */
internal fun spanText(text: String, start: Int, end: Int): String = app.forumlistener.digest.cpSlice(text, start, end)

/** text.find(sub) in code points, or -1. */
internal fun pyFind(text: String, sub: String): Int {
    val index = text.indexOf(sub)
    return if (index < 0) -1 else text.codePointCount(0, index)
}

/** A Python truth test for an optional float (None and 0.0 are false). */
internal fun Double?.truthy(): Boolean = this != null && this != 0.0
