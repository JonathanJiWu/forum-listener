package app.forumlistener.digest.speech

import java.math.BigInteger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

// A port of Python's html.unescape() (Lib/html/__init__.py): numeric references with the HTML5 rules for
// invalid code points, and every HTML5 named reference, with or without its ";" where HTML allows that.

/** html.entities.html5: "amp;" → "&", "amp" → "&", … (html5_entities.json, written by tools/parity_speech.py). */
internal val HTML5_ENTITIES: Map<String, String> by lazy {
    (Json.parseToJsonElement(speechResource("html5_entities.json")) as JsonObject)
        .mapValues { it.value.jsonPrimitive.content }
}

/** html._invalid_charrefs: what the HTML5 parser reads instead of these numeric references. */
internal val INVALID_CHARREFS: Map<Int, String> = mapOf(
    0x00 to "�", 0x0d to "\r", 0x80 to "€", 0x81 to "\u0081", 0x82 to "‚", 0x83 to "ƒ",
    0x84 to "„", 0x85 to "…", 0x86 to "†", 0x87 to "‡", 0x88 to "ˆ", 0x89 to "‰",
    0x8a to "Š", 0x8b to "‹", 0x8c to "Œ", 0x8d to "\u008D", 0x8e to "Ž", 0x8f to "\u008F",
    0x90 to "\u0090", 0x91 to "‘", 0x92 to "’", 0x93 to "“", 0x94 to "”", 0x95 to "•",
    0x96 to "–", 0x97 to "—", 0x98 to "˜", 0x99 to "™", 0x9a to "š", 0x9b to "›",
    0x9c to "œ", 0x9d to "\u009D", 0x9e to "ž", 0x9f to "Ÿ",
)

/** html._invalid_codepoints: numeric references to these are dropped. */
internal val INVALID_CODEPOINTS: Set<Int> = buildSet {
    addAll(0x1..0x8)
    addAll(0xe..0x1f)
    addAll(0x7f..0x9f)
    addAll(0xfdd0..0xfdef)
    add(0xb)
    for (plane in 0..0x10) {
        add(plane * 0x10000 + 0xfffe)
        add(plane * 0x10000 + 0xffff)
    }
}

private val CHARREF = pyRegex("""&(#[0-9]+;?|#[xX][0-9a-fA-F]+;?|[^\t\n\u000C <\&#;]{1,32};?)""")

private val MAX_CODE_POINT: BigInteger = BigInteger.valueOf(0x10FFFF)

/** html.unescape(). */
internal fun htmlUnescape(text: String): String {
    if ('&' !in text) return text
    return CHARREF.replace(text) { replaceCharref(it.groupValues[1]) }
}

private fun replaceCharref(s: String): String {
    if (s[0] == '#') {
        val num = if (s[1] == 'x' || s[1] == 'X') BigInteger(s.substring(2).trimEnd(';'), 16)
        else BigInteger(s.substring(1).trimEnd(';'))
        if (num > MAX_CODE_POINT) return "�"
        val cp = num.toInt()
        INVALID_CHARREFS[cp]?.let { return it }
        if (cp in 0xD800..0xDFFF) return "�"
        if (cp in INVALID_CODEPOINTS) return ""
        return cpString(cp)
    }
    HTML5_ENTITIES[s]?.let { return it }
    // The longest name that is a known reference ("&ampx" is "&x"), as the standard defines.
    val ends = ArrayList<Int>()  // UTF-16 end of each code-point prefix
    var i = 0
    while (i < s.length) {
        i += Character.charCount(s.codePointAt(i))
        ends.add(i)
    }
    for (x in ends.size - 1 downTo 2) {  // Python: for x in range(len(s)-1, 1, -1): s[:x]
        val end = ends[x - 1]
        HTML5_ENTITIES[s.substring(0, end)]?.let { return it + s.substring(end) }
    }
    return "&$s"
}
