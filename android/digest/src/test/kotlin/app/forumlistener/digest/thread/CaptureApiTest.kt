package app.forumlistener.digest.thread

import app.forumlistener.digest.DigestJson
import app.forumlistener.digest.Parity
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The public functions of Capture.kt and Normalize.kt, and the constants Python's capture.py has. */
class CaptureApiTest {
    private val golden = Parity.file("thread/cases/golden_small_smoke.input.json").readBytes()

    @Test
    fun constantsAreThePythonOnes() {
        val constants = ThreadFixtures.json("capture.json").jsonObject.getValue("constants").jsonObject
        assertEquals(constants.getValue("max_bundle_bytes").jsonPrimitive.int, MAX_BUNDLE_BYTES)
        assertEquals(constants.getValue("max_inflated_bytes").jsonPrimitive.int, MAX_INFLATED_BYTES)
        assertEquals(constants.getValue("bundle_format").jsonPrimitive.content, BUNDLE_FORMAT)
        assertEquals(constants.getValue("legacy_bundle_formats").jsonArray.map { it.jsonPrimitive.content }, LEGACY_BUNDLE_FORMATS)
    }

    @Test
    fun aFileOverTheLimitIsRefused() {
        val error = assertThrows(CaptureException::class.java) { loadBundleBytes(ByteArray(MAX_BUNDLE_BYTES + 1)) }
        assertEquals("The file is larger than 64 MB.", error.message)
    }

    @Test
    fun gzipReadsTheSame() {
        val gzipped = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(golden) } }.toByteArray()
        assertEquals(parseBytes(golden), parseBytes(gzipped))
        assertEquals(loadBundleBytes(golden), loadBundleBytes(gzipped))
    }

    @Test
    fun loadBundleBytesIsParseThenCoerce() {
        val raw = parseBytes(golden)
        assertEquals(coerceBundle(raw), loadBundleBytes(golden))
        val thread = (raw as JsonObject).getValue("listings").jsonArray[0]
        assertEquals("browser_extension", coerceBundle(thread, source = "browser_extension").getValue("source").jsonPrimitive.content)
        assertEquals("file_import", loadBundleBytes(DigestJson.encodeToString(JsonArray.serializer(), thread as JsonArray).toByteArray())
            .getValue("source").jsonPrimitive.content)
    }

    @Test
    fun normalizeChecksTheBundleAgain() {
        val error = assertThrows(CaptureException::class.java) { normalizeBundle(JsonObject(mapOf("format" to JsonPrimitive("x")))) }
        assertEquals("Unsupported capture format 'x'.", error.message)
    }

    @Test
    fun otherPythonErrorsAreReportedAsTheServerDoes() {
        val bundle = loadBundleBytes(golden).toMutableMap()
        bundle["client"] = JsonPrimitive("full") // client.get("mode"): AttributeError in Python
        val error = assertThrows(CaptureException::class.java) { normalizeBundle(JsonObject(bundle)) }
        assertEquals("The capture could not be read (AttributeError: 'str' object has no attribute 'get').", error.message)
    }

    @Test
    fun normalizingTwiceGivesTheSameSnapshot() {
        val bundle = loadBundleBytes(golden)
        val first = normalizeBundle(bundle)
        val second = normalizeBundle(bundle)
        assertEquals(first, second)
        assertTrue(first.id.matches(Regex("sn_[0-9a-f]{16}")))
    }

    @Test
    fun authorKeysAreThePythonOnes() {
        // author_keys(["Bob", "alice", "bob"]) in Python. Names that differ only in case get the long key.
        val python = mapOf("alice" to "AFPMA", "Bob" to "AZWP3DYKIZTMEILS2U5EQJTDT", "bob" to "AQG3DPWH42LDNUY2Z42LDCE5B")
        val keys = authorKeys(listOf("Bob", "alice", "bob"))
        assertEquals(python, keys)
        assertEquals(python.keys.toList(), keys.keys.toList())
        assertEquals(keys, authorKeys(listOf("bob", "alice", "Bob", "alice")))
    }
}
