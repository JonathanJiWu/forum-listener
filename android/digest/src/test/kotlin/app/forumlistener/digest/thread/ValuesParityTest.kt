package app.forumlistener.digest.thread

import app.forumlistener.digest.Parity
import java.math.BigInteger
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test

/**
 * How JSON values read (values.json, tools/parity_thread.py): Python's type, truthiness, str() and repr(),
 * and the conversions normalize.py makes: _score() (int()), _edited() (float()) and pydantic's float fields.
 */
class ValuesParityTest {
    @Test
    fun sameAsPython() {
        val corpus = ThreadFixtures.json("values.json").jsonArray.map { it.jsonObject }
        val problems = ArrayList<String>()
        for (case in corpus) {
            val text = case.getValue("json").jsonPrimitive.content
            val value = try {
                parsePythonJson(text)
            } catch (e: Exception) {
                problems.add("$text: $e")
                continue
            }
            fun check(field: String, actual: JsonElement) {
                val expected = case.getValue(field)
                val same = if (field == "score" && expected is JsonPrimitive && !expected.isString && expected !is JsonNull) {
                    actual is JsonPrimitive && !actual.isString && expected.content == actual.content // exact ints
                } else {
                    Parity.firstDifference(expected, actual) == null
                }
                if (!same) problems.add("$text: $field: expected $expected, found $actual")
            }
            check("type", JsonPrimitive(typeName(value)))
            check("truthy", JsonPrimitive(truthy(value)))
            check("str", JsonPrimitive(pyStr(value)))
            check("repr", JsonPrimitive(pyRepr(value)))
            check("score", outcome { pyScore(value) })
            check("edited", outcome { pyEdited(value) })
            check("pydantic_float", outcome { Validator("Post").run { float("created_utc", value).also { check() } } })
        }
        ThreadFixtures.failures("values", corpus.size, problems)
    }

    /** As the fixture writes a result: a number, null, "nan" / "inf" / "-inf", or {"error": class}. */
    private fun outcome(block: () -> Any?): JsonElement = try {
        when (val v = block()) {
            null -> JsonNull
            is BigInteger -> JsonUnquotedLiteral(v.toString())
            is Double -> when {
                v.isNaN() -> JsonPrimitive("nan")
                v.isInfinite() -> JsonPrimitive(if (v > 0) "inf" else "-inf")
                else -> JsonPrimitive(v)
            }
            else -> error("unexpected result $v")
        }
    } catch (e: PyCrash) {
        JsonObject(mapOf("error" to JsonPrimitive(e.type)))
    }
}
