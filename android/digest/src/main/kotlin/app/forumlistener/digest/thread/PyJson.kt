package app.forumlistener.digest.thread

import java.math.BigInteger
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// json.loads() as Python reads a capture: strict JSON plus NaN, Infinity and -Infinity; numbers with "."
// or an exponent are floats, the others ints of any size; a repeated key keeps its first place and its
// last value; text is checked strictly (no control characters in strings, no trailing commas). It never
// recurses, so a deeply nested file can't overflow the stack.

/** The JSON is not valid (Python's json.JSONDecodeError). */
internal class JsonSyntaxError(message: String, val position: Int) : Exception("$message (char $position)")

/**
 * How deep lists and dicts may nest. Python's json module raises RecursionError past its recursion limit,
 * which is 9998 levels for Python 3.13 called from the top level (fewer from inside a deep call stack).
 */
internal const val MAX_JSON_DEPTH = 9998

internal fun parsePythonJson(text: String): JsonElement = PyJsonParser(text).parse()

private class PyJsonParser(private val text: String) {
    private var i = 0

    private class Frame(val list: ArrayList<JsonElement>?, val map: LinkedHashMap<String, JsonElement>?) {
        var key: String = ""
    }

    private fun fail(message: String): Nothing = throw JsonSyntaxError(message, i)

    private fun skipWhitespace() {
        while (i < text.length) {
            val c = text[i]
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') i++ else break
        }
    }

    fun parse(): JsonElement {
        if (text.startsWith("﻿")) fail("Unexpected UTF-8 BOM (decode using utf-8-sig)")
        val stack = ArrayList<Frame>()
        var value: JsonElement
        outer@ while (true) {
            // A value is expected here.
            skipWhitespace()
            if (i >= text.length) fail("Expecting value")
            when (text[i]) {
                '{' -> {
                    i++
                    skipWhitespace()
                    if (i < text.length && text[i] == '}') {
                        i++
                        value = JsonObject(emptyMap())
                    } else {
                        val frame = Frame(null, LinkedHashMap())
                        frame.key = readKey()
                        push(stack, frame)
                        continue@outer
                    }
                }
                '[' -> {
                    i++
                    skipWhitespace()
                    if (i < text.length && text[i] == ']') {
                        i++
                        value = JsonArray(emptyList())
                    } else {
                        push(stack, Frame(ArrayList(), null))
                        continue@outer
                    }
                }
                else -> value = readScalar()
            }
            // A value is complete: add it to the container it belongs to, closing containers that end.
            while (true) {
                val frame = stack.lastOrNull() ?: break@outer
                skipWhitespace()
                if (frame.list != null) {
                    frame.list.add(value)
                    if (i < text.length && text[i] == ',') {
                        i++
                        skipWhitespace()
                        if (i < text.length && text[i] == ']') fail("Illegal trailing comma before end of array")
                        continue@outer
                    }
                    if (i < text.length && text[i] == ']') {
                        i++
                        stack.removeAt(stack.size - 1)
                        value = JsonArray(frame.list)
                        continue
                    }
                    fail("Expecting ',' delimiter")
                } else {
                    frame.map!![frame.key] = value
                    if (i < text.length && text[i] == ',') {
                        i++
                        skipWhitespace()
                        if (i < text.length && text[i] == '}') fail("Illegal trailing comma before end of object")
                        frame.key = readKey()
                        continue@outer
                    }
                    if (i < text.length && text[i] == '}') {
                        i++
                        stack.removeAt(stack.size - 1)
                        value = JsonObject(frame.map)
                        continue
                    }
                    fail("Expecting ',' delimiter")
                }
            }
        }
        skipWhitespace()
        if (i != text.length) fail("Extra data")
        return value
    }

    private fun push(stack: ArrayList<Frame>, frame: Frame) {
        if (stack.size >= MAX_JSON_DEPTH) {
            throw PyCrash("RecursionError", "maximum recursion depth exceeded while decoding a JSON document")
        }
        stack.add(frame)
    }

    /** `"key" :` at the start of an object member. */
    private fun readKey(): String {
        skipWhitespace()
        if (i >= text.length || text[i] != '"') fail("Expecting property name enclosed in double quotes")
        val key = readString()
        skipWhitespace()
        if (i >= text.length || text[i] != ':') fail("Expecting ':' delimiter")
        i++
        return key
    }

    private fun readScalar(): JsonElement {
        val c = text[i]
        return when {
            c == '"' -> JsonPrimitive(readString())
            text.startsWith("null", i) -> { i += 4; JsonNull }
            text.startsWith("true", i) -> { i += 4; JsonPrimitive(true) }
            text.startsWith("false", i) -> { i += 5; JsonPrimitive(false) }
            text.startsWith("NaN", i) -> { i += 3; pyFloatElement(Double.NaN) }
            text.startsWith("Infinity", i) -> { i += 8; pyFloatElement(Double.POSITIVE_INFINITY) }
            text.startsWith("-Infinity", i) -> { i += 9; pyFloatElement(Double.NEGATIVE_INFINITY) }
            c == '-' || c in '0'..'9' -> readNumber()
            else -> fail("Expecting value")
        }
    }

    private fun digit(at: Int): Boolean = at < text.length && text[at] in '0'..'9'

    private fun readNumber(): JsonElement {
        val start = i
        if (text[i] == '-') i++
        when {
            digit(i) && text[i] != '0' -> while (digit(i)) i++
            digit(i) -> i++ // a single 0: no leading zeros
            else -> { i = start; fail("Expecting value") }
        }
        var isFloat = false
        if (i + 1 < text.length && text[i] == '.' && digit(i + 1)) {
            isFloat = true
            i += 2
            while (digit(i)) i++
        }
        if (i < text.length && (text[i] == 'e' || text[i] == 'E')) {
            val exponentStart = i
            i++
            if (i < text.length && (text[i] == '+' || text[i] == '-')) i++
            if (digit(i)) {
                isFloat = true
                while (digit(i)) i++
            } else {
                i = exponentStart // not an exponent: the "e" is left over, and fails as extra text
            }
        }
        val literal = text.substring(start, i)
        if (isFloat) return pyFloatElement(literal.toDouble())
        val digits = literal.length - (if (literal.startsWith("-")) 1 else 0)
        if (tooManyIntDigits(digits)) throw intDigitsError(digits)
        return pyIntElement(BigInteger(literal))
    }

    private fun readString(): String {
        val begin = i
        i++ // the opening quote
        val out = StringBuilder()
        while (true) {
            if (i >= text.length) { i = begin; fail("Unterminated string starting at") }
            val c = text[i]
            when {
                c == '"' -> { i++; return out.toString() }
                c == '\\' -> {
                    i++
                    if (i >= text.length) { i = begin; fail("Unterminated string starting at") }
                    when (text[i]) {
                        '"' -> out.append('"')
                        '\\' -> out.append('\\')
                        '/' -> out.append('/')
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000C')
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        'u' -> {
                            if (i + 5 > text.length) fail("Invalid \\uXXXX escape")
                            val hex = text.substring(i + 1, i + 5)
                            if (!hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                                fail("Invalid \\uXXXX escape")
                            }
                            // A surrogate pair escaped as two \u escapes ends up as the same two UTF-16
                            // units that Python joins into one character; a lone one stays lone.
                            out.append(hex.toInt(16).toChar())
                            i += 4
                        }
                        else -> fail("Invalid \\escape")
                    }
                    i++
                }
                c < ' ' -> fail("Invalid control character at")
                else -> { out.append(c); i++ }
            }
        }
    }
}
