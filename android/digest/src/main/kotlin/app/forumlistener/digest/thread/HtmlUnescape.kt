package app.forumlistener.digest.thread

import java.math.BigInteger

// html.unescape() from Python's html module: numeric references (with the HTML5 replacements for invalid
// numbers) and named ones (HTML5_ENTITIES), including names written without their ";" ("&amp" or
// "&copy2024"), for which the longest known name that starts the text is used.

private val CHARREF = Regex("&(#[0-9]+;?|#[xX][0-9a-fA-F]+;?|[^\\t\\n\\f <&#;]{1,32};?)")

/** html._invalid_charrefs: numbers that stand for another character (mostly Windows-1252). */
private val INVALID_CHARREFS: Map<Int, String> = mapOf(
    0x00 to "�", 0x0d to "\r", 0x80 to "€", 0x81 to "\u0081", 0x82 to "‚", 0x83 to "ƒ",
    0x84 to "„", 0x85 to "…", 0x86 to "†", 0x87 to "‡", 0x88 to "ˆ", 0x89 to "‰",
    0x8a to "Š", 0x8b to "‹", 0x8c to "Œ", 0x8d to "\u008D", 0x8e to "Ž", 0x8f to "\u008F",
    0x90 to "\u0090", 0x91 to "‘", 0x92 to "’", 0x93 to "“", 0x94 to "”", 0x95 to "•",
    0x96 to "–", 0x97 to "—", 0x98 to "˜", 0x99 to "™", 0x9a to "š", 0x9b to "›",
    0x9c to "œ", 0x9d to "\u009D", 0x9e to "ž", 0x9f to "Ÿ",
)

/** html._invalid_codepoints: numbers that are dropped. */
private fun isInvalidCodepoint(cp: Int): Boolean =
    cp in 0x1..0x8 || cp == 0xb || cp in 0xe..0x1f || cp in 0x7f..0x9f || cp in 0xfdd0..0xfdef ||
        (cp and 0xffff) >= 0xfffe

private val MAX_CODE_POINT = BigInteger.valueOf(0x10FFFF)

/**
 * html.unescape().
 *
 * @throws IllegalArgumentException for a decimal reference of more than 4300 digits, which Python's int()
 *   refuses (ValueError).
 */
fun htmlUnescape(text: String): String {
    if ('&' !in text) return text
    return CHARREF.replace(text) { replaceCharref(it.groupValues[1]) }
}

private fun replaceCharref(ref: String): String {
    if (ref[0] == '#') {
        val num = if (ref[1] == 'x' || ref[1] == 'X') {
            BigInteger(ref.substring(2).trimEnd(';'), 16)
        } else {
            val digits = ref.substring(1).trimEnd(';')
            if (tooManyIntDigits(digits.length)) throw intDigitsError(digits.length)
            BigInteger(digits)
        }
        if (num <= BigInteger.valueOf(0x9f)) INVALID_CHARREFS[num.toInt()]?.let { return it }
        if (num > MAX_CODE_POINT) return "�"
        val cp = num.toInt()
        if (cp in 0xD800..0xDFFF) return "�"
        if (isInvalidCodepoint(cp)) return ""
        return String(Character.toChars(cp))
    }
    HTML5_ENTITIES[ref]?.let { return it }
    // The longest name that starts the text ("&notit;" is "¬it;").
    val cps = ref.codePoints().toArray()
    for (x in cps.size - 1 downTo 2) {
        HTML5_ENTITIES[String(cps, 0, x)]?.let { return it + String(cps, x, cps.size - x) }
    }
    return "&$ref"
}
