package app.forumlistener.digest.pipeline

import app.forumlistener.digest.Parity
import app.forumlistener.digest.pyFloatRepr
import app.forumlistener.digest.schema.Contribution
import kotlin.math.abs
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Small functions give what the Python ones gave, value by value (fixtures: tools/parity_pipeline.py). */
class UnitsParityTest {
    private val units: JsonObject by lazy { Parity.json("pipeline/units.json").jsonObject }

    private fun rows(key: String): List<JsonArray> = units.getValue(key).jsonArray.map { it.jsonArray }

    private val JsonElement.text: String? get() = (this as? JsonPrimitive)?.contentOrNull

    /** f(value), or {"error": <Python exception type>} for the behaviours that raise in Python. */
    private fun attempt(f: () -> Any?): JsonElement = try {
        json(f())
    } catch (e: IndexOutOfBoundsException) {
        JsonObject(mapOf("error" to JsonPrimitive("IndexError")))
    }

    @Test
    fun counts() {
        for (row in rows("count_words")) {
            val n = row[0].jsonPrimitive.int
            Parity.assertJsonEquals(row, jsonOf(n, countWords(n), countPhrase(n), countPhrase(n, "reply")), "count_words($n)")
        }
        for (row in rows("support_phrase")) {
            val (a, s, p) = Triple(row[0].jsonPrimitive.int, row[1].jsonPrimitive.double, row[2].jsonPrimitive.int)
            assertEquals("support_phrase($a, $s, $p)", row[3].text, supportPhrase(a, s, p))
        }
        for (row in rows("max_contributions")) {
            assertEquals(row[1].jsonPrimitive.int, maxContributions(row[0].jsonPrimitive.int))
        }
    }

    @Test
    fun verdictsAndTallies() {
        for (row in rows("find_verdict")) assertEquals("find_verdict(${row[0]})", row[1].text, findVerdict(row[0].text))
        for (row in rows("tally")) {
            val tally = (row[0] as? JsonObject)?.mapValues { it.value.jsonPrimitive.int }
            Parity.assertJsonEquals(
                row,
                jsonOf(row[0], attempt { renderTally(tally) }, attempt { renderTally(tally, speech = true) }),
                "tally(${row[0]})",
            )
        }
    }

    @Test
    fun textChecks() {
        for (row in rows("injection")) {
            assertEquals("looks_like_injection(${row[0]})", row[1].jsonPrimitive.boolean, looksLikeInjection(row[0].text))
        }
        for (row in rows("raw_username")) {
            assertEquals("has_raw_username(${row[0]})", row[1].jsonPrimitive.boolean, hasRawUsername(row[0].text!!))
        }
        for (row in rows("numbers")) {
            Parity.assertJsonEquals(row[1], json(numbersIn(row[0].text!!).map { listOf(it.first, it.second) }), "_numbers(${row[0]})")
        }
        for (row in rows("estimate_tokens")) {
            assertEquals("estimate_tokens(${row[0]})", row[1].jsonPrimitive.int, estimateTokens(row[0].text!!))
        }
        for (row in rows("attr")) assertEquals("attr(${row[0]})", row[1].text, attr(row[0].text))
    }

    @Test
    fun descriptors() {
        for (row in rows("descriptor")) {
            val descriptor = descriptorFor(row[0].text)
            Parity.assertJsonEquals(row, jsonOf(row[0], descriptor, roleNoun(descriptor)), "descriptor_for(${row[0]})")
        }
        for (row in rows("role_noun")) assertEquals("role_noun(${row[0]})", row[1].text, roleNoun(row[0].text))
    }

    @Test
    fun numberFormats() {
        for (row in rows("format_g")) assertEquals("{${row[0]}:g}", row[1].text, pyFormatG(row[0].jsonPrimitive.double))
        for (row in rows("percent")) assertEquals("{${row[0]}:.0%}", row[1].text, pyPercent0(row[0].jsonPrimitive.double))
        // CPython's math.log1p is the C library's. The fixture machine's glibc takes its FMA code path, which differs
        // from fdlibm (StrictMath, the same on every device) by one ulp for a few inputs (175 and 184 here); glibc's
        // own answer depends on the CPU. So: within one ulp, and exact for nearly every row.
        val log1p = rows("log1p")
        var inexact = 0
        for (row in log1p) {
            val expected = row[1].jsonPrimitive.content.toDouble()
            val actual = pyLog1p(row[0].jsonPrimitive.double)
            if (pyFloatRepr(actual) == row[1].text) continue
            inexact++
            assertTrue("log1p(${row[0]}): ${row[1].text} vs ${pyFloatRepr(actual)}", abs(actual - expected) <= Math.ulp(expected))
        }
        assertTrue("$inexact of ${log1p.size} log1p values differ", inexact * 50 <= log1p.size)
        for (row in rows("fsum")) {
            val values = row[0].jsonArray.map { it.jsonPrimitive.double }
            assertEquals("sum(${row[0]})", row[1].jsonPrimitive.double, pySum(values), 0.0)
        }
    }

    @Test
    fun triageOfEveryThread() {
        assertTrue(units.getValue("triage").jsonArray.isNotEmpty())
        for (item in units.getValue("triage").jsonArray) {
            val o = item.jsonObject
            val snapshot = loadSnapshot(o.str("thread"))
            val budget = (o["budget"] as? JsonPrimitive)?.intOrNull
            val tri = triage(snapshot, budget, o.getValue("max_tokens").jsonPrimitive.int, o.getValue("min_tokens").jsonPrimitive.int)
            val actual = JsonObject(
                mapOf(
                    "thread" to o.getValue("thread"), "budget" to (o["budget"] ?: JsonNull),
                    "max_tokens" to o.getValue("max_tokens"), "min_tokens" to o.getValue("min_tokens"),
                    "noise" to JsonObject(tri.noise.mapValues { JsonPrimitive(it.value) }),
                    "agreements" to JsonArray(tri.agreements.map { encode(Contribution.serializer(), it) }),
                    "selected" to json(tri.selected),
                    "skipped_budget" to json(tri.skippedBudget),
                    "chunks" to JsonArray(
                        tri.chunks.map {
                            JsonObject(
                                mapOf(
                                    "id" to JsonPrimitive(it.id), "comment_ids" to json(it.commentIds),
                                    "context_ids" to json(it.contextIds), "includes_post" to JsonPrimitive(it.includesPost),
                                    "tokens" to JsonPrimitive(it.tokens),
                                ),
                            )
                        },
                    ),
                    "thread_type_hint" to JsonPrimitive(tri.threadTypeHint),
                ),
            )
            Parity.assertJsonEquals(o, actual, "triage(${o["thread"]}, budget=$budget, ${o["max_tokens"]}, ${o["min_tokens"]})")
            // The noise dict's order is the walk order, as in Python.
            assertEquals(o.obj("noise").keys.toList(), tri.noise.keys.toList())
        }
    }

    @Test
    fun quotes() {
        val quotes = Parity.json("pipeline/quotes.json").jsonObject
        for (item in quotes.getValue("find_quote").jsonArray) {
            val row = item.jsonArray
            val exclude = (row[2] as? JsonArray)?.map { span -> span.jsonArray.map { it.jsonPrimitive.int } }
            val found = findQuote(row[0].text, row[1].text, exclude, fuzzy = row[3].jsonPrimitive.boolean)
            assertEquals("find_quote(${row[0]}, fuzzy=${row[3]})", row[4].text, found)
        }
        for (item in quotes.getValue("ratio").jsonArray) {
            val row = item.jsonArray
            val ratio = SequenceMatcher(row[0].text!!, row[1].text!!).ratio()
            assertEquals("ratio(${row[0].text?.take(40)}, ${row[1].text?.take(40)})", row[2].jsonPrimitive.double, ratio, 0.0)
        }
    }

    @Test
    fun speakableFallback() {
        val rows = Parity.json("pipeline/speakable.json").jsonObject.getValue("fallback").jsonArray
        assertTrue(rows.size > 100)
        for (item in rows) {
            val row = item.jsonArray
            assertEquals("_fallback_speakable(${row[0]})", row[1].text, fallbackSpeakable(row[0].text!!))
        }
    }

    @Test
    fun speakableHookFallsBackOnErrors() {
        val saved = Speakable.username
        try {
            Speakable.username = { throw IllegalStateException("no speech module") }
            assertEquals(fallbackSpeakable("garlic_bread_gwen"), speakable("garlic_bread_gwen"))
            Speakable.username = { name -> "spoken $name" }
            assertEquals("spoken x", speakable("x"))
        } finally {
            Speakable.username = saved
        }
    }
}
