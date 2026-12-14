package app.forumlistener.digest

import app.forumlistener.digest.schema.Analysis
import app.forumlistener.digest.schema.DigestDoc
import app.forumlistener.digest.thread.ThreadSnapshot
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.int
import org.junit.Assert.assertEquals
import org.junit.Test

/** The Kotlin models read and write the same JSON as the Python ones (fixtures: tools/parity_types.py). */
class TypesRoundTripTest {
    private fun <T> roundTrip(path: String, serializer: KSerializer<T>) {
        val original = Parity.json(path)
        val decoded = DigestJson.decodeFromJsonElement(serializer, original)
        Parity.assertJsonEquals(original, DigestJson.encodeToJsonElement(serializer, decoded), path)
    }

    @Test
    fun snapshots() {
        roundTrip("types/small_smoke.snapshot.json", ThreadSnapshot.serializer())
        roundTrip("types/aita_car.snapshot.json", ThreadSnapshot.serializer())
    }

    @Test
    fun analyses() {
        roundTrip("types/small_smoke.analysis.json", Analysis.serializer())
        roundTrip("types/aita_car.analysis.json", Analysis.serializer())
    }

    @Test
    fun digests() {
        roundTrip("types/small_smoke.digest.json", DigestDoc.serializer())
        roundTrip("types/aita_car.digest.json", DigestDoc.serializer())
    }

    @Test
    fun snapshotHelpers() {
        val snapshot = DigestJson.decodeFromJsonElement(ThreadSnapshot.serializer(), Parity.json("types/aita_car.snapshot.json"))
        val walked = snapshot.walk().map { it.id }.toList()
        assertEquals(snapshot.comments.size, walked.size)
        for (id in walked) {
            val ancestors = snapshot.ancestors(id)
            assertEquals(snapshot.comments.getValue(id).depth, ancestors.size)
        }
    }

    @Test
    fun hashesMatchPython() {
        val vectors = Parity.json("types/hashes.json").jsonObject
        for (item in vectors.getValue("values").jsonArray) {
            val o = item.jsonObject
            assertEquals(o.getValue("stable_json").jsonPrimitive.content, stableJson(o.getValue("value")))
            assertEquals(o.getValue("hash").jsonPrimitive.content, hashObj(o.getValue("value")))
        }
        val sha = vectors.getValue("sha256_hex").jsonObject
        val parts = sha.getValue("parts").jsonArray.map { it.jsonPrimitive.content }
        assertEquals(sha.getValue("hex").jsonPrimitive.content, sha256Hex(*parts.toTypedArray()))
        for (item in vectors.getValue("b32").jsonArray) {
            val o = item.jsonObject
            assertEquals(o.getValue("value").jsonPrimitive.content,
                b32(o.getValue("data").jsonPrimitive.content, o.getValue("length").jsonPrimitive.int))
        }
    }

    @Test
    fun snapshotIdIsTheContentHashOfThePythonFields() {
        // normalize.py: hash_obj({post, comments: sorted (id, parent_id, body_md, score), stubs, focus}).
        val raw = Parity.json("types/aita_car.snapshot.json").jsonObject
        val snapshot = DigestJson.decodeFromJsonElement(ThreadSnapshot.serializer(), raw)
        val comments = snapshot.comments.values.sortedWith(compareBy(PY_STRING_ORDER) { it.id }).map {
            kotlinx.serialization.json.buildJsonArray {
                add(kotlinx.serialization.json.JsonPrimitive(it.id))
                add(kotlinx.serialization.json.JsonPrimitive(it.parentId))
                add(kotlinx.serialization.json.JsonPrimitive(it.bodyMd))
                add(kotlinx.serialization.json.JsonPrimitive(it.score))
            }
        }
        val material = JsonObject(mapOf(
            "post" to DigestJson.encodeToJsonElement(app.forumlistener.digest.thread.Post.serializer(), snapshot.post),
            "comments" to kotlinx.serialization.json.JsonArray(comments),
            "stubs" to DigestJson.encodeToJsonElement(
                kotlinx.serialization.builtins.ListSerializer(app.forumlistener.digest.thread.MoreStub.serializer()), snapshot.stubs),
            "focus" to kotlinx.serialization.json.JsonPrimitive(snapshot.coverage.focusCommentId),
        ))
        assertEquals(snapshot.id, "sn_" + hashObj(material).take(16))
    }

    @Test
    fun pythonFormatting() {
        assertEquals("0.12", pyFixed(0.125, 2))
        assertEquals("2.67", pyFixed(2.675, 2))
        assertEquals(0.12, pyRound(0.125, 2), 0.0)
        assertEquals(2L, pyRoundInt(2.5))
        assertEquals(4L, pyRoundInt(3.5))
        assertEquals("1,234,567", humanInt(1234567))
        assertEquals("a b", normalizeWs("  a  \n b \u0085"))
        assertEquals(listOf("a", "b"), pySplit(" a　b "))
        assertEquals(3, wordCount("it’s a well-known"))
        assertEquals(2, cpLen("🎧a"))
        assertEquals("🎧", cpSlice("🎧a", 0, 1))
        assertEquals("December 2nd, 2024", spokenDate("2024-12-02T10:00:00Z", withYear = true))
        assertEquals("Dec 2, 2024", shortDate(1733133600.0))
        assertEquals("2024-12-02T10:00:00Z", iso(1733133600.5))
    }
}
