package app.forumlistener.digest.thread

import app.forumlistener.digest.DigestJson
import app.forumlistener.digest.Parity
import java.io.File
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * load_bundle_bytes + normalize_bundle, as the server's import_capture runs them, on every case that
 * tools/parity_thread.py wrote: the golden threads, bundles from the extension's capture code and edge
 * cases. The snapshot (its id included) is the one Python made, or the error is the same.
 */
@RunWith(Parameterized::class)
class NormalizeParityTest(private val name: String) {
    @Test
    fun sameAsPython() {
        val expected = ThreadFixtures.json("cases/$name.expected.json").jsonObject
        val input = listOf(".input.json", ".input.json.gz").map { File(CASES, name + it) }.single { it.isFile }
        val source = expected.getValue("source").jsonPrimitive.content
        val result = runCatching { normalizeBundle(loadBundleBytes(input.readBytes(), source)) }

        val expectedSnapshot = expected["snapshot"]?.jsonObject
        if (expectedSnapshot == null) {
            ThreadFixtures.assertSameError(expected, result.exceptionOrNull(), name)
            return
        }
        val snapshot = result.getOrThrow()
        var actual = DigestJson.encodeToJsonElement(ThreadSnapshot.serializer(), snapshot).jsonObject
        if (expectedSnapshot.getValue("captured_at").jsonPrimitive.content == NOW) {
            // The capture had no time: both sides use the current time.
            assertTrue(snapshot.capturedAt, ISO_TIME.matches(snapshot.capturedAt))
            actual = JsonObject(actual + ("captured_at" to JsonPrimitive(NOW)))
        }
        assertEquals("$name: id", expectedSnapshot.getValue("id").jsonPrimitive.content, snapshot.id)
        Parity.assertJsonEquals(expectedSnapshot, actual, name)
        // Python's dicts keep their insertion order, and the order of comments and authors is used.
        for (key in listOf("comments", "authors")) {
            assertEquals("$name: order of $key", expectedSnapshot.getValue(key).jsonObject.keys.toList(),
                actual.getValue(key).jsonObject.keys.toList())
        }
    }

    companion object {
        private const val NOW = "<now>"
        private val ISO_TIME = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z")
        private val CASES: File = Parity.file("thread/cases")

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun cases(): List<Array<Any>> = CASES.listFiles()!!.map { it.name }
            .filter { it.endsWith(".expected.json") }
            .map { it.removeSuffix(".expected.json") }
            .sorted()
            .map { arrayOf<Any>(it) }
    }
}
