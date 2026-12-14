package app.forumlistener.digest.thread

import app.forumlistener.digest.isPySpace
import app.forumlistener.digest.pyFloatRepr
import app.forumlistener.digest.pyStrip
import java.math.BigDecimal
import java.math.BigInteger
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral

// How the Python code sees a capture. listener/reddit/capture.py reads it with Python's json module, and
// normalize.py then works on plain Python values (dict, list, str, int, float, bool, None): it calls str()
// on them, tests whether they are true, converts them with int() and float(), and pydantic checks the
// model fields. The helpers here give the same answers for the same JSON, so that a capture with odd
// values (a score written as "12", an id written as a number) reads the same on both sides.
//
// JSON numbers are kept as JsonUnquotedLiteral text, written the way Python writes the value back: an
// int as its digits ("-0" is 0), a float as repr() writes it ("1e+16", "100.0"), or NaN / Infinity /
// -Infinity, which Python's json module reads and writes too.

/**
 * An exception the Python code raises that is not a CaptureError ([type] is the Python class name). The
 * public functions that read a capture report it as a [CaptureException].
 */
internal class PyCrash(val type: String, val detail: String) : IllegalArgumentException("$type: $detail")

/** The Python type of a JSON value (a missing key reads as None, as dict.get() returns it). */
internal enum class PyType(val pyName: String) {
    NONE("NoneType"), BOOL("bool"), INT("int"), FLOAT("float"), STR("str"), LIST("list"), DICT("dict"),
}

private val INT_LITERAL = Regex("-?[0-9]+")

internal fun pyType(value: JsonElement?): PyType = when (value) {
    null, JsonNull -> PyType.NONE
    is JsonObject -> PyType.DICT
    is JsonArray -> PyType.LIST
    is JsonPrimitive -> when {
        value.isString -> PyType.STR
        value.content == "true" || value.content == "false" -> PyType.BOOL
        INT_LITERAL.matches(value.content) -> PyType.INT
        value.content.toDoubleOrNull() != null -> PyType.FLOAT
        else -> PyType.STR // an unquoted literal that is no number (only from a lenient parser)
    }
}

internal fun typeName(value: JsonElement?): String = pyType(value).pyName

internal fun pyInt(value: JsonElement?): BigInteger = BigInteger((value as JsonPrimitive).content)

internal fun pyFloat(value: JsonElement?): Double = (value as JsonPrimitive).content.toDouble()

internal fun pyIntElement(value: BigInteger): JsonPrimitive = JsonUnquotedLiteral(value.toString())

internal fun pyFloatElement(value: Double): JsonPrimitive = JsonUnquotedLiteral(pyFloatRepr(value))

/** The text of a str value. */
internal fun strContent(value: JsonElement?): String = (value as JsonPrimitive).content

internal fun isStr(value: JsonElement?): Boolean = pyType(value) == PyType.STR

/** `value == text` in Python: only a str can equal a str. */
internal fun pyEqStr(value: JsonElement?, text: String): Boolean = isStr(value) && strContent(value) == text

/** bool(value). NaN is true, as in Python. */
internal fun truthy(value: JsonElement?): Boolean = when (pyType(value)) {
    PyType.NONE -> false
    PyType.BOOL -> (value as JsonPrimitive).content == "true"
    PyType.INT -> pyInt(value).signum() != 0
    PyType.FLOAT -> pyFloat(value) != 0.0
    PyType.STR -> strContent(value).isNotEmpty()
    PyType.LIST -> (value as JsonArray).isNotEmpty()
    PyType.DICT -> (value as JsonObject).isNotEmpty()
}

/** `a or b`. */
internal fun pyOr(value: JsonElement?, default: JsonElement): JsonElement = if (truthy(value)) value!! else default

/** `obj.get(key)`: an AttributeError unless [obj] is a dict. */
internal fun pyGet(obj: JsonElement?, key: String): JsonElement? {
    if (obj is JsonObject) return obj[key]
    throw PyCrash("AttributeError", "'${typeName(obj)}' object has no attribute 'get'")
}

/** `obj[key]` for a dict: a KeyError when the key is missing. */
internal fun pyItem(obj: JsonElement?, key: String): JsonElement {
    if (obj !is JsonObject) {
        throw PyCrash("TypeError", "'${typeName(obj)}' object is not subscriptable")
    }
    return obj[key] ?: throw PyCrash("KeyError", reprStr(key))
}

/** `value[0]` for a value that is true. */
internal fun pyFirst(value: JsonElement): JsonElement = when (pyType(value)) {
    PyType.LIST -> (value as JsonArray)[0]
    PyType.STR -> JsonPrimitive(firstCodePoint(strContent(value)))
    PyType.DICT -> throw PyCrash("KeyError", "0")
    else -> throw PyCrash("TypeError", "'${typeName(value)}' object is not subscriptable")
}

private fun firstCodePoint(text: String): String = text.substring(0, Character.charCount(text.codePointAt(0)))

/** The code points of [text], each as a string (what iterating over a Python str gives). */
internal fun codePointStrings(text: String): List<String> {
    val out = ArrayList<String>(text.length)
    var i = 0
    while (i < text.length) {
        val n = Character.charCount(text.codePointAt(i))
        out.add(text.substring(i, i + n))
        i += n
    }
    return out
}

/** `for item in value`: the items of a list, the keys of a dict, the characters of a str. */
internal fun pyIter(value: JsonElement?): List<JsonElement> = when (pyType(value)) {
    PyType.LIST -> value as JsonArray
    PyType.DICT -> (value as JsonObject).keys.map(::JsonPrimitive)
    PyType.STR -> codePointStrings(strContent(value)).map(::JsonPrimitive)
    else -> throw PyCrash("TypeError", "'${typeName(value)}' object is not iterable")
}

/** `reversed(value)`. */
internal fun pyReversed(value: JsonElement?): List<JsonElement> = when (pyType(value)) {
    PyType.LIST, PyType.DICT, PyType.STR -> pyIter(value).asReversed()
    else -> throw PyCrash("TypeError", "'${typeName(value)}' object is not reversible")
}

/** `needle in value` for a str needle. */
internal fun pyContains(value: JsonElement?, needle: String): Boolean = when (pyType(value)) {
    PyType.STR -> needle in strContent(value)
    PyType.LIST -> (value as JsonArray).any { pyEqStr(it, needle) }
    PyType.DICT -> needle in (value as JsonObject)
    else -> throw PyCrash("TypeError", "argument of type '${typeName(value)}' is not iterable")
}

/** A TypeError unless [value] can go in a set or be a dict key. */
internal fun requireHashable(value: JsonElement?) {
    val type = pyType(value)
    if (type == PyType.LIST || type == PyType.DICT) throw PyCrash("TypeError", "unhashable type: '${type.pyName}'")
}

/** `value in {"a", "b", None, ...}` for a set of str (and None when [withNone]). */
internal fun pyInSet(value: JsonElement?, set: Set<String>, withNone: Boolean): Boolean {
    requireHashable(value)
    return when (pyType(value)) {
        PyType.NONE -> withNone
        PyType.STR -> strContent(value) in set
        else -> false
    }
}

/** `str.strip()` on a value: an AttributeError unless it is a str. */
internal fun pyStripValue(value: JsonElement?): String {
    if (!isStr(value)) throw PyCrash("AttributeError", "'${typeName(value)}' object has no attribute 'strip'")
    return pyStrip(strContent(value))
}

// ------------------------------------------------------------------------------------------ str(), repr()
/** str(value). */
internal fun pyStr(value: JsonElement?): String = if (isStr(value)) strContent(value) else pyRepr(value)

/** repr(value), as Python writes lists and dicts of JSON values. */
internal fun pyRepr(value: JsonElement?): String {
    val out = StringBuilder()
    // A stack instead of recursion: a capture can nest lists very deeply.
    val stack = ArrayList<Any?>()
    stack.add(Pending(value))
    while (stack.isNotEmpty()) {
        when (val item = stack.removeAt(stack.size - 1)) {
            is String -> out.append(item)
            is Pending -> {
                val v = item.value
                when (pyType(v)) {
                    PyType.LIST -> {
                        val list = v as JsonArray
                        out.append('[')
                        stack.add("]")
                        for (i in list.indices.reversed()) {
                            stack.add(Pending(list[i]))
                            if (i > 0) stack.add(", ")
                        }
                    }
                    PyType.DICT -> {
                        val entries = (v as JsonObject).entries.toList()
                        out.append('{')
                        stack.add("}")
                        for (i in entries.indices.reversed()) {
                            stack.add(Pending(entries[i].value))
                            stack.add(reprStr(entries[i].key) + ": ")
                            if (i > 0) stack.add(", ")
                        }
                    }
                    else -> out.append(scalarRepr(v))
                }
            }
        }
    }
    return out.toString()
}

private class Pending(val value: JsonElement?)

private fun scalarRepr(value: JsonElement?): String = when (pyType(value)) {
    PyType.NONE -> "None"
    PyType.BOOL -> if (truthy(value)) "True" else "False"
    PyType.INT -> pyInt(value).toString()
    PyType.FLOAT -> floatRepr(pyFloat(value))
    PyType.STR -> reprStr(strContent(value))
    else -> error("not a scalar")
}

/** repr(float): "1e+16", "0.1", "inf", "nan". */
internal fun floatRepr(value: Double): String = when {
    value.isNaN() -> "nan"
    value.isInfinite() -> if (value > 0) "inf" else "-inf"
    else -> pyFloatRepr(value)
}

/** repr(str): Python's choice of quotes and escapes (non-printable characters as \x, \u or \U). */
internal fun reprStr(text: String): String {
    val quote = if ('\'' in text && '"' !in text) '"' else '\''
    val out = StringBuilder(text.length + 2).append(quote)
    var i = 0
    while (i < text.length) {
        val cp = text.codePointAt(i)
        i += Character.charCount(cp)
        when {
            cp == quote.code || cp == '\\'.code -> out.append('\\').append(cp.toChar())
            cp == '\t'.code -> out.append("\\t")
            cp == '\n'.code -> out.append("\\n")
            cp == '\r'.code -> out.append("\\r")
            cp < 0x20 || cp == 0x7f -> out.append("\\x").append(hex(cp, 2))
            cp < 0x7f || isPrintable(cp) -> out.appendCodePoint(cp)
            cp <= 0xff -> out.append("\\x").append(hex(cp, 2))
            cp <= 0xffff -> out.append("\\u").append(hex(cp, 4))
            else -> out.append("\\U").append(hex(cp, 8))
        }
    }
    return out.append(quote).toString()
}

private fun hex(value: Int, width: Int): String = Integer.toHexString(value).padStart(width, '0')

/** str.isprintable() for one character (not ASCII). */
private fun isPrintable(cp: Int): Boolean = when (Character.getType(cp).toByte()) {
    Character.CONTROL, Character.FORMAT, Character.SURROGATE, Character.PRIVATE_USE, Character.UNASSIGNED,
    Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR, Character.SPACE_SEPARATOR -> false
    else -> true
}

// ------------------------------------------------------------------------------------------- int(), float()
private const val INT_MAX_STR_DIGITS = 4300

/** Python's limit on the digits of an int read from text (sys.get_int_max_str_digits()). */
internal fun intDigitsError(digits: Int): PyCrash = PyCrash(
    "ValueError",
    "Exceeds the limit ($INT_MAX_STR_DIGITS digits) for integer string conversion: value has $digits digits; " +
        "use sys.set_int_max_str_digits() to increase the limit",
)

internal fun tooManyIntDigits(digits: Int): Boolean = digits > INT_MAX_STR_DIGITS

/**
 * The text int() and float() parse: other spaces become " ", decimal digits of any script become ASCII
 * digits, and anything else that is not ASCII ends the text with "?" (which then fails to parse).
 */
private fun asciiNumberText(text: String): String {
    val out = StringBuilder(text.length)
    var i = 0
    while (i < text.length) {
        val cp = text.codePointAt(i)
        i += Character.charCount(cp)
        when {
            cp < 127 -> out.append(cp.toChar())
            cp <= 0xffff && isPySpace(cp.toChar()) -> out.append(' ')
            Character.getType(cp) == Character.DECIMAL_DIGIT_NUMBER.toInt() -> out.append('0' + Character.digit(cp, 10))
            else -> return out.append('?').toString()
        }
    }
    return out.toString()
}

/** The white space that int() and float() skip around a number (C's isspace). */
private fun isCSpace(c: Char): Boolean = c == ' ' || c in '\t'..'\r'

/** int(text): null where Python raises ValueError. */
internal fun parsePyInt(text: String): BigInteger? {
    val s = asciiNumberText(text)
    var i = 0
    while (i < s.length && isCSpace(s[i])) i++
    var negative = false
    if (i < s.length && (s[i] == '+' || s[i] == '-')) {
        negative = s[i] == '-'
        i++
    }
    if (i >= s.length || s[i] !in '0'..'9') return null
    val digits = StringBuilder()
    while (i < s.length) {
        val c = s[i]
        if (c in '0'..'9') {
            digits.append(c)
            i++
        } else if (c == '_' && i + 1 < s.length && s[i + 1] in '0'..'9') {
            i++
        } else {
            break
        }
    }
    while (i < s.length && isCSpace(s[i])) i++
    if (i != s.length || tooManyIntDigits(digits.length)) return null
    val value = BigInteger(digits.toString())
    return if (negative) value.negate() else value
}

// ASCII letters in any case (not IGNORE_CASE, which would also take a dotless ı for an i).
private val SPECIAL_FLOAT = Regex("[+-]?(?:[iI][nN][fF](?:[iI][nN][iI][tT][yY])?|[nN][aA][nN])")
private val DECIMAL_FLOAT = Regex("[+-]?(?:[0-9]+\\.?[0-9]*|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?")

/** A float written in ASCII (the grammar of Python's float() and of Rust's f64 parser), or null. */
private fun parseFloatLiteral(s: String): Double? {
    if (SPECIAL_FLOAT.matches(s)) {
        val negative = s.startsWith("-")
        val body = s.trimStart('+', '-')
        return when {
            body[0] == 'n' || body[0] == 'N' -> Double.NaN
            negative -> Double.NEGATIVE_INFINITY
            else -> Double.POSITIVE_INFINITY
        }
    }
    return if (DECIMAL_FLOAT.matches(s)) s.toDouble() else null
}

/** float(text): null where Python raises ValueError. */
internal fun parsePyFloat(text: String): Double? {
    val s = asciiNumberText(text)
    var start = 0
    var end = s.length
    while (start < end && isCSpace(s[start])) start++
    if (start == end) return null
    while (end > start + 1 && isCSpace(s[end - 1])) end--
    var body = s.substring(start, end)
    if ('_' in body) {
        // Underscores only between digits (PEP 515).
        var prev = '\u0000'
        for (c in body) {
            if (c == '_') {
                if (prev !in '0'..'9') return null
            } else if (prev == '_' && c !in '0'..'9') {
                return null
            }
            prev = c
        }
        if (prev == '_') return null
        body = body.replace("_", "")
    }
    return parseFloatLiteral(body)
}

/** float(an int): an OverflowError past the largest float. */
internal fun intToFloat(value: BigInteger): Double {
    val d = value.toDouble()
    if (d.isInfinite()) throw PyCrash("OverflowError", "int too large to convert to float")
    return d
}

/** int(value) as normalize.py's _score() calls it: null for bool, None and what int() refuses. */
internal fun pyScore(value: JsonElement?): BigInteger? = when (pyType(value)) {
    PyType.NONE, PyType.BOOL, PyType.LIST, PyType.DICT -> null
    PyType.INT -> pyInt(value)
    PyType.FLOAT -> {
        val d = pyFloat(value)
        when {
            d.isNaN() -> null
            d.isInfinite() -> throw PyCrash("OverflowError", "cannot convert float infinity to integer")
            else -> BigDecimal(d).toBigInteger()
        }
    }
    PyType.STR -> parsePyInt(strContent(value))
}

/** normalize.py's _edited(): float(value), or null for None, False, 0 and what float() refuses. */
internal fun pyEdited(value: JsonElement?): Double? = when (pyType(value)) {
    PyType.NONE, PyType.LIST, PyType.DICT -> null
    PyType.BOOL -> if (truthy(value)) 1.0 else null
    PyType.INT -> pyInt(value).let { if (it.signum() == 0) null else intToFloat(it) }
    PyType.FLOAT -> pyFloat(value).let { if (it == 0.0) null else it }
    PyType.STR -> parsePyFloat(strContent(value))
}

// ------------------------------------------------------------------------------------------- pydantic
/** A field that pydantic refuses (the model is not made: ValidationError). */
internal class FieldError(val model: String, val field: String, val problem: String, val input: JsonElement?)

internal fun validationError(errors: List<FieldError>): PyCrash {
    val first = errors.first()
    val text = StringBuilder("${errors.size} validation error${if (errors.size > 1) "s" else ""} for ${first.model}")
    for (e in errors) {
        text.append('\n').append(e.field).append("\n  ").append(e.problem)
            .append(" [input_value=").append(pyRepr(e.input)).append(", input_type=").append(typeName(e.input)).append(']')
    }
    return PyCrash("ValidationError", text.toString())
}

/** Collects the field errors of one model, as pydantic reports them all at once. */
internal class Validator(private val model: String) {
    private val errors = ArrayList<FieldError>()

    /** A `str` field (or `str | None` when [optional]). */
    fun str(field: String, value: JsonElement?, optional: Boolean = true): String? = when (pyType(value)) {
        PyType.STR -> strContent(value)
        PyType.NONE -> if (optional) null else fail(field, "Input should be a valid string", value)
        else -> fail(field, "Input should be a valid string", value)
    }

    /** A required `str` field. */
    fun requiredStr(field: String, value: JsonElement?): String = str(field, value, optional = false) ?: ""

    /** A `float | None` field, in pydantic's lax mode (numbers, bools and numeric text). */
    fun float(field: String, value: JsonElement?): Double? = when (pyType(value)) {
        PyType.NONE -> null
        PyType.BOOL -> if (truthy(value)) 1.0 else 0.0
        PyType.INT -> pyInt(value).toDouble().let { if (it.isInfinite()) fail(field, FLOAT_PROBLEM, value) else it }
        PyType.FLOAT -> pyFloat(value)
        PyType.STR -> pydanticFloat(strContent(value)) ?: fail(field, "Input should be a valid number, unable to parse string as a number", value)
        PyType.LIST, PyType.DICT -> fail(field, FLOAT_PROBLEM, value)
    }

    private fun fail(field: String, problem: String, value: JsonElement?): Nothing? {
        errors.add(FieldError(model, field, problem, value))
        return null
    }

    /** Throws the ValidationError if a field was refused. */
    fun check() {
        if (errors.isNotEmpty()) throw validationError(errors)
    }

    private companion object {
        const val FLOAT_PROBLEM = "Input should be a valid number"
    }
}

/** Rust's char::is_whitespace (the White_Space property), which pydantic trims numbers with. */
private fun isRustSpace(c: Char): Boolean = isPySpace(c) && c !in '\u001c'..'\u001f'

/** pydantic's str → float: the trimmed text as a number, else the text without its underscores. */
internal fun pydanticFloat(text: String): Double? {
    parseFloatLiteral(text.trim(::isRustSpace))?.let { return it }
    if (text.startsWith("_") || text.endsWith("_") || "__" in text) return null
    return parseFloatLiteral(text.replace("_", ""))
}
