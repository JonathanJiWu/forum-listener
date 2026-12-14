package app.forumlistener.digest

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.fail

/** Test helpers for comparing the Kotlin port with fixtures the Python code wrote (tools/parity_*.py). */
object Parity {
    /** The repository root (the Gradle test task passes it). */
    val repoDir: File by lazy {
        System.getProperty("repo.dir")?.let(::File) ?: generateSequence(File("").absoluteFile) { it.parentFile }
            .first { File(it, "pyproject.toml").isFile }
    }

    /** A fixture under android/digest/src/test/resources/parity/. */
    fun file(path: String): File = File(repoDir, "android/digest/src/test/resources/parity/$path")

    fun json(path: String): JsonElement = Json.parseToJsonElement(file(path).readText())

    /**
     * Fails with the first difference between two JSON trees. Numbers are compared by value (Python
     * writes 1.0 where Kotlin may write 1), objects by key regardless of order.
     */
    fun assertJsonEquals(expected: JsonElement, actual: JsonElement, where: String = "$") {
        val difference = firstDifference(expected, actual, where) ?: return
        fail(difference)
    }

    fun firstDifference(expected: JsonElement, actual: JsonElement, where: String = "$"): String? {
        when {
            expected is JsonObject && actual is JsonObject -> {
                val missing = expected.keys - actual.keys
                if (missing.isNotEmpty()) return "$where: missing keys $missing"
                val extra = actual.keys - expected.keys
                if (extra.isNotEmpty()) return "$where: unexpected keys $extra"
                for (key in expected.keys) {
                    firstDifference(expected.getValue(key), actual.getValue(key), "$where.$key")?.let { return it }
                }
                return null
            }
            expected is JsonArray && actual is JsonArray -> {
                if (expected.size != actual.size) {
                    return "$where: ${expected.size} items expected, ${actual.size} found\n" +
                        "  expected: ${preview(expected)}\n  actual:   ${preview(actual)}"
                }
                for (i in expected.indices) firstDifference(expected[i], actual[i], "$where[$i]")?.let { return it }
                return null
            }
            expected is JsonNull || actual is JsonNull ->
                return if (expected is JsonNull && actual is JsonNull) null
                else "$where: expected ${preview(expected)}, found ${preview(actual)}"
            expected is JsonPrimitive && actual is JsonPrimitive -> {
                if (expected.isString != actual.isString) return "$where: expected ${preview(expected)}, found ${preview(actual)}"
                if (expected.isString) {
                    return if (expected.content == actual.content) null
                    else "$where: expected ${preview(expected)}, found ${preview(actual)}"
                }
                val a = expected.content.toDoubleOrNull()
                val b = actual.content.toDoubleOrNull()
                val same = if (a != null && b != null) a == b else expected.content == actual.content
                return if (same) null else "$where: expected ${expected.content}, found ${actual.content}"
            }
            else -> return "$where: expected ${preview(expected)}, found ${preview(actual)}"
        }
    }

    private fun preview(value: JsonElement): String = value.toString().let { if (it.length > 300) it.take(300) + "…" else it }
}
