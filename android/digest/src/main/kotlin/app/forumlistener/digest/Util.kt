package app.forumlistener.digest

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Small helpers shared across the module: a port of listener/util.py, plus the pieces of Python's
// behaviour that the ported code depends on and that Kotlin does differently.
//
// Porting rules (Python → Kotlin) that keep the two implementations in step:
// - Regular expressions: don't use \w, \s, \d or \b. Python, the JVM and Android (ICU) each read them
//   differently. Use the classes below: "[$W]" for \w, "[$S]" for \s, "\\p{Nd}" for \d, [WB] for \b.
// - Python strings are indexed by code point, Kotlin strings by UTF-16 unit. Offsets that are stored
//   (spans) or limits that matter (len(), slicing) use the code-point helpers below.
// - round() and f"{x:.2f}" round half to even on the exact binary value: use [pyRound] and [pyFixed],
//   not Math.round or String.format.
// - str.split(), str.strip(): [pySplit], [pyStrip]. Floor division and modulo of negative numbers
//   differ too (Math.floorDiv, Math.floorMod).

/** Python's `\w` for str patterns, for use inside a character class: letters, numbers and `_`. */
const val W = "\\p{L}\\p{N}_"

/** Python's `\s` (str.isspace()), for use inside a character class. */
const val S = "\\t\\n\\u000B\\f\\r\\u001C-\\u001F \\u0085\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000"

/** Python's `\b`: a boundary between a word character and anything else (or the ends of the text). */
const val WB = "(?:(?<=[$W])(?![$W])|(?<![$W])(?=[$W]))"

/** Python's `\B`. */
const val NWB = "(?:(?<=[$W])(?=[$W])|(?<![$W])(?![$W]))"

private val WS_RUN = Regex("[$S]+")
private val SPACE_CHARS: Set<Char> = buildSet {
    addAll(listOf('\t', '\n', '\u000B', '\u000C', '\r', '\u001C', '\u001D', '\u001E', '\u001F', ' ', '\u0085', ' ',
        ' ', ' ', ' ', ' ', ' ', '　'))
    for (c in ' '..' ') add(c)
}

/** str.isspace() for one character. */
fun isPySpace(c: Char): Boolean = c in SPACE_CHARS

/** str.strip() with no arguments. */
fun pyStrip(text: String): String = text.trim(::isPySpace)

fun pyLStrip(text: String): String = text.trimStart(::isPySpace)

fun pyRStrip(text: String): String = text.trimEnd(::isPySpace)

/** str.split() with no arguments: runs of whitespace, no empty parts. */
fun pySplit(text: String): List<String> = text.split(WS_RUN).filter { it.isNotEmpty() }

/** len(text) in Python: the number of code points. */
fun cpLen(text: String): Int = text.codePointCount(0, text.length)

/** text[start:end] in Python (code-point indices; negative values count from the end; clamped). */
fun cpSlice(text: String, start: Int? = null, end: Int? = null): String {
    val n = cpLen(text)
    fun clamp(i: Int?, default: Int): Int = when {
        i == null -> default
        i < 0 -> maxOf(0, n + i)
        else -> minOf(n, i)
    }
    val from = clamp(start, 0)
    val to = clamp(end, n)
    if (from >= to) return ""
    val a = text.offsetByCodePoints(0, from)
    val b = text.offsetByCodePoints(a, to - from)
    return text.substring(a, b)
}

/** The UTF-16 index of code point [cp] in [text] (for turning a stored span into a substring range). */
fun cpToIndex(text: String, cp: Int): Int = text.offsetByCodePoints(0, cp.coerceIn(0, cpLen(text)))

/** The code-point offset of UTF-16 index [index] in [text]. */
fun indexToCp(text: String, index: Int): Int = text.codePointCount(0, index.coerceIn(0, text.length))

/** Compares strings by code point, as Python does (Kotlin compares UTF-16 units). */
val PY_STRING_ORDER: Comparator<String> = Comparator { a, b ->
    var i = 0
    var j = 0
    while (i < a.length && j < b.length) {
        val ca = a.codePointAt(i)
        val cb = b.codePointAt(j)
        if (ca != cb) return@Comparator ca.compareTo(cb)
        i += Character.charCount(ca)
        j += Character.charCount(cb)
    }
    (a.length - i).compareTo(b.length - j)
}

// ------------------------------------------------------------------ hashing
fun sha256Hex(vararg parts: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    for (part in parts) {
        digest.update(part.toByteArray(Charsets.UTF_8))
        digest.update(0)
    }
    return digest.digest().toHex()
}

fun sha256HexBytes(vararg parts: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256")
    for (part in parts) {
        digest.update(part)
        digest.update(0)
    }
    return digest.digest().toHex()
}

private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }

/** hash_obj(): the SHA-256 of [stableJson]. Build [value] with the same shape as the Python object. */
fun hashObj(value: JsonElement): String = sha256Hex(stableJson(value))

/** base64.b32encode(sha256(data)) without padding, cut to [length] characters (upper case). */
fun b32(data: String, length: Int): String =
    base32(MessageDigest.getInstance("SHA-256").digest(data.toByteArray(Charsets.UTF_8))).take(length)

private const val B32_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

/** RFC 4648 base32 without padding. */
fun base32(bytes: ByteArray): String {
    val out = StringBuilder()
    var buffer = 0
    var bits = 0
    for (b in bytes) {
        buffer = (buffer shl 8) or (b.toInt() and 0xff)
        bits += 8
        while (bits >= 5) {
            out.append(B32_ALPHABET[(buffer shr (bits - 5)) and 31])
            bits -= 5
        }
    }
    if (bits > 0) out.append(B32_ALPHABET[(buffer shl (5 - bits)) and 31])
    return out.toString()
}

private val random = SecureRandom()

/** new_id(): [prefix] plus random base32 in lower case, e.g. "ep_mzxw6ytb". */
fun newId(prefix: String, nbytes: Int = 6): String =
    prefix + base32(ByteArray(nbytes).also(random::nextBytes)).lowercase(Locale.ROOT)

// --------------------------------------------------------------- stable json
/**
 * json.dumps(obj, sort_keys=True, separators=(",", ":"), ensure_ascii=False), as listener/util.py's
 * stable_json writes it, so hashes of the same data match the Python ones.
 */
fun stableJson(value: JsonElement): String = StringBuilder().also { writeStable(value, it) }.toString()

private fun writeStable(value: JsonElement, out: StringBuilder) {
    when (value) {
        is JsonNull -> out.append("null")
        is JsonObject -> {
            out.append('{')
            value.keys.sortedWith(PY_STRING_ORDER).forEachIndexed { i, key ->
                if (i > 0) out.append(',')
                writeString(key, out)
                out.append(':')
                writeStable(value.getValue(key), out)
            }
            out.append('}')
        }
        is JsonArray -> {
            out.append('[')
            value.forEachIndexed { i, item ->
                if (i > 0) out.append(',')
                writeStable(item, out)
            }
            out.append(']')
        }
        is JsonPrimitive -> when {
            value.isString -> writeString(value.content, out)
            value.content == "true" || value.content == "false" -> out.append(value.content)
            isFloatLiteral(value.content) -> out.append(pyFloatRepr(value.content.toDouble()))
            else -> out.append(value.content)
        }
    }
}

private fun isFloatLiteral(text: String): Boolean =
    text.any { it == '.' || it == 'e' || it == 'E' } || text == "NaN" || text.endsWith("Infinity")

private fun writeString(text: String, out: StringBuilder) {
    out.append('"')
    for (c in text) {
        when (c) {
            '"' -> out.append("\\\"")
            '\\' -> out.append("\\\\")
            '\n' -> out.append("\\n")
            '\r' -> out.append("\\r")
            '\t' -> out.append("\\t")
            '\b' -> out.append("\\b")
            '\u000C' -> out.append("\\f")
            else -> if (c < ' ') out.append("\\u%04x".format(c.code)) else out.append(c)
        }
    }
    out.append('"')
}

/** repr(float) in Python: the shortest digits that read back as the same double, in Python's layout. */
fun pyFloatRepr(value: Double): String {
    if (value.isNaN()) return "NaN"
    if (value.isInfinite()) return if (value > 0) "Infinity" else "-Infinity"
    if (value == 0.0) return if (1.0 / value < 0) "-0.0" else "0.0"
    val negative = value < 0
    val exact = BigDecimal(Math.abs(value))
    var shortest: BigDecimal? = null
    for (precision in 1..17) {
        val rounded = exact.round(MathContext(precision, RoundingMode.HALF_EVEN))
        if (rounded.toDouble() == Math.abs(value)) {
            shortest = rounded
            break
        }
    }
    val decimal = (shortest ?: exact.round(MathContext(17, RoundingMode.HALF_EVEN))).stripTrailingZeros()
    val digits = decimal.unscaledValue().toString()
    // value = 0.d1d2...dn × 10^decpt
    val decpt = digits.length - decimal.scale()
    val body = if (decpt <= -4 || decpt > 16) {
        val mantissa = if (digits.length == 1) digits else digits[0] + "." + digits.substring(1)
        val exp = decpt - 1
        mantissa + "e" + (if (exp < 0) "-" else "+") + Math.abs(exp).toString().padStart(2, '0')
    } else if (decpt <= 0) {
        "0." + "0".repeat(-decpt) + digits
    } else if (decpt < digits.length) {
        digits.substring(0, decpt) + "." + digits.substring(decpt)
    } else {
        digits + "0".repeat(decpt - digits.length) + ".0"
    }
    return if (negative) "-$body" else body
}

// ------------------------------------------------------------------ numbers
/** round(value, ndigits) in Python: half to even, on the exact binary value. */
fun pyRound(value: Double, ndigits: Int): Double {
    if (value.isNaN() || value.isInfinite()) return value
    return BigDecimal(value).setScale(ndigits, RoundingMode.HALF_EVEN).toDouble()
}

/** round(value) in Python (no ndigits): the nearest integer, ties to even. */
fun pyRoundInt(value: Double): Long = BigDecimal(value).setScale(0, RoundingMode.HALF_EVEN).toLong()

/** f"{value:.{digits}f}" in Python. */
fun pyFixed(value: Double, digits: Int): String {
    if (value.isNaN()) return "nan"
    if (value.isInfinite()) return if (value > 0) "inf" else "-inf"
    val text = BigDecimal(value).setScale(digits, RoundingMode.HALF_EVEN).toPlainString()
    // Python keeps the sign of a negative value that rounds to zero ("-0.0").
    return if (value < 0 && !text.startsWith("-")) "-$text" else text
}

/** f"{n:,}" for an int, or "?" for None (human_int). */
fun humanInt(n: Int?): String = if (n == null) "?" else String.format(Locale.US, "%,d", n)

fun humanInt(n: Long?): String = if (n == null) "?" else String.format(Locale.US, "%,d", n)

fun ordinal(n: Int): String {
    val suffix = if (n % 100 in 10..20) "th" else when (n % 10) {
        1 -> "st"
        2 -> "nd"
        3 -> "rd"
        else -> "th"
    }
    return "$n$suffix"
}

fun formatDuration(seconds: Double?): String {
    if (seconds == null) return "–"
    val total = pyRoundInt(seconds)
    val hours = total / 3600
    val minutes = (total % 3600) / 60
    val secs = total % 60
    return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, secs) else "%d:%02d".format(minutes, secs)
}

// -------------------------------------------------------------------- dates
private val ISO_OUT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)

/** iso(): "2024-05-01T12:00:00Z" for now, an epoch time in seconds, or an [Instant]. */
fun iso(epochSeconds: Double? = null): String =
    isoOf(if (epochSeconds == null) Instant.now() else Instant.ofEpochMilli(Math.floor(epochSeconds * 1000).toLong()))

fun isoOf(instant: Instant): String = ISO_OUT.format(instant.atOffset(ZoneOffset.UTC))

/** parse_iso(): accepts "…Z", an offset, or no zone (read as UTC); null when it can't be read. */
fun parseIso(value: String?): OffsetDateTime? {
    if (value.isNullOrEmpty()) return null
    val text = value.replace("Z", "+00:00")
    return try {
        OffsetDateTime.parse(text)
    } catch (e: DateTimeParseException) {
        try {
            java.time.LocalDateTime.parse(text).atOffset(ZoneOffset.UTC)
        } catch (e2: DateTimeParseException) {
            try {
                java.time.LocalDate.parse(text).atStartOfDay().atOffset(ZoneOffset.UTC)
            } catch (e3: DateTimeParseException) {
                null
            }
        }
    }
}

private fun dateOf(value: Any?): OffsetDateTime? = when (value) {
    null -> null
    is OffsetDateTime -> value
    is String -> parseIso(value)
    is Number -> Instant.ofEpochMilli(Math.floor(value.toDouble() * 1000).toLong()).atOffset(ZoneOffset.UTC)
    else -> null
}

/** spoken_date(): "December 2nd" (optionally ", 2024") from an ISO string, epoch seconds or a date. */
fun spokenDate(value: Any?, withYear: Boolean = false): String {
    val date = dateOf(value)?.withOffsetSameInstant(ZoneOffset.UTC) ?: return "an unknown date"
    val month = date.month.getDisplayName(java.time.format.TextStyle.FULL, Locale.US)
    val text = "$month ${ordinal(date.dayOfMonth)}"
    return if (withYear) "$text, ${date.year}" else text
}

/** short_date(): "Dec 2, 2024", or "?". */
fun shortDate(value: Any?): String {
    val date = dateOf(value)?.withOffsetSameInstant(ZoneOffset.UTC) ?: return "?"
    val month = date.month.getDisplayName(java.time.format.TextStyle.SHORT, Locale.US)
    return "$month ${date.dayOfMonth}, ${date.year}"
}

// --------------------------------------------------------------------- text
private val QUOTE_FOLD: Map<Char, String> = mapOf(
    '‘' to "'", '’' to "'", '‚' to "'", '‛' to "'", '′' to "'",
    '“' to "\"", '”' to "\"", '„' to "\"", '″' to "\"",
    '–' to "-", '—' to "-", '−' to "-", ' ' to " ", '…' to "...",
)

fun normalizeWs(text: String): String = pyStrip(WS_RUN.replace(text, " "))

/** fold_text(): typographic quotes and dashes folded, whitespace collapsed, lower case (fuzzy matching). */
fun foldText(text: String): String {
    val folded = StringBuilder(text.length)
    for (c in text) folded.append(QUOTE_FOLD[c] ?: c)
    return normalizeWs(folded.toString()).lowercase(Locale.ROOT)
}

private val WORD = Regex("[$W'’-]+")

fun wordCount(text: String): Int = WORD.findAll(text).count()

fun truncateWords(text: String, limit: Int): String {
    val words = pySplit(text)
    if (words.size <= limit) return pyStrip(text)
    return words.take(limit).joinToString(" ").trimEnd(',', ';', ':') + "…"
}
