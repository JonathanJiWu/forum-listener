package app.forumlistener.digest.thread

import app.forumlistener.digest.Parity
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail

/** The fixtures tools/parity_thread.py writes (android/digest/src/test/resources/parity/thread/). */
internal object ThreadFixtures {
    /** A fixture, read as Python's json module reads it (they may hold NaN, Infinity and big ints). */
    fun json(path: String): JsonElement = parsePythonJson(Parity.file("thread/$path").readText())

    /** The first object whose keys are not in the same order (Python keeps the order of dicts), or null. */
    fun keyOrderDifference(expected: JsonElement, actual: JsonElement, where: String = "$"): String? {
        when {
            expected is JsonObject && actual is JsonObject -> {
                if (expected.keys.toList() != actual.keys.toList()) {
                    return "$where: keys in the order ${expected.keys}, found ${actual.keys}"
                }
                for (key in expected.keys) {
                    keyOrderDifference(expected.getValue(key), actual.getValue(key), "$where.$key")?.let { return it }
                }
            }
            expected is JsonArray && actual is JsonArray && expected.size == actual.size ->
                for (i in expected.indices) keyOrderDifference(expected[i], actual[i], "$where[$i]")?.let { return it }
        }
        return null
    }

    /**
     * Checks a failure against a fixture's {"error": message, "error_type": "CaptureError"} (the message
     * must be the same) or {"error_type": class} for another Python exception, which the port reports as
     * "The capture could not be read (class: ...)." (the rest of Python's message is not compared).
     */
    fun assertSameError(expected: JsonObject, failure: Throwable?, where: String) {
        val type = expected.getValue("error_type").jsonPrimitive.content
        if (failure == null) fail("$where: Python raised $type, the port did not fail")
        if (failure !is CaptureException) throw AssertionError("$where: Python raised $type, the port threw $failure", failure)
        if (type == "CaptureError") {
            assertEquals(where, expected.getValue("error").jsonPrimitive.content, failure.message)
        } else {
            val prefix = "The capture could not be read ($type: "
            assertTrue("$where: expected a message starting with '$prefix', found '${failure.message}'",
                failure.message!!.startsWith(prefix) && failure.message!!.endsWith(")."))
        }
    }

    fun failures(what: String, total: Int, problems: List<String>) {
        if (problems.isNotEmpty()) fail("${problems.size} of $total $what differ from Python:\n" + problems.joinToString("\n"))
    }
}
