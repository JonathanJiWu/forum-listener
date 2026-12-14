package app.forumlistener.digest.thread

import app.forumlistener.digest.Parity
import java.util.Base64
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * parse_bytes + coerce_bundle on the inputs of capture.json (tools/parity_thread.py): gzip, JSON as
 * Python's json module reads it, the size limits (made smaller for the test, as Python's were) and every
 * check of coerce_bundle. The bundle is the same, keys in the same order, or the error is the same.
 */
@RunWith(Parameterized::class)
class CaptureParityTest(private val name: String, private val case: JsonObject) {
    @Test
    fun sameAsPython() {
        val data = case["text"]?.jsonPrimitive?.content?.toByteArray(Charsets.UTF_8)
            ?: Base64.getDecoder().decode(case.getValue("base64").jsonPrimitive.content)
        val maxBundle = case["max_bundle_bytes"]?.jsonPrimitive?.int ?: MAX_BUNDLE_BYTES
        val maxInflated = case["max_inflated_bytes"]?.jsonPrimitive?.int ?: MAX_INFLATED_BYTES
        val source = case.getValue("source").jsonPrimitive.content
        val result = runCatching { python { coerce(parseBytes(data, maxBundle, maxInflated), source) } }

        val expected = case["bundle"]
        if (expected == null) {
            ThreadFixtures.assertSameError(case, result.exceptionOrNull(), name)
            return
        }
        val bundle = result.getOrThrow()
        Parity.assertJsonEquals(expected, bundle, name)
        assertNull(ThreadFixtures.keyOrderDifference(expected, bundle, name))
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun cases(): List<Array<Any>> = ThreadFixtures.json("capture.json").jsonObject.getValue("cases").jsonArray
            .map { val case = it.jsonObject; arrayOf(case.getValue("name").jsonPrimitive.content, case) }
    }
}
