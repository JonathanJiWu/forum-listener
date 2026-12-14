package app.forumlistener.digest.llm

import app.forumlistener.digest.DigestJson
import app.forumlistener.digest.Parity
import app.forumlistener.digest.pipeline.DigestOptions
import app.forumlistener.digest.pipeline.estimateCost
import app.forumlistener.digest.thread.ThreadSnapshot
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Prices, estimates and prompt versions match the Python code (fixtures: tools/parity_pipeline.py). */
class PricingParityTest {
    private val pricing: JsonObject by lazy { Parity.json("pipeline/pricing.json").jsonObject }

    private val JsonElement.model: String? get() = (this as? JsonPrimitive)?.contentOrNull

    @Before
    fun noOverrides() {
        Pricing.environment = { null } // the fixtures were made without LISTENER_PRICE_* overrides
    }

    @After
    fun restore() {
        Pricing.environment = System::getenv
    }

    @Test
    fun families() {
        for (item in pricing.getValue("family").jsonArray) {
            val row = item.jsonArray
            assertEquals("family(${row[0]})", row[1].jsonPrimitive.content, Pricing.family(row[0].model))
        }
    }

    @Test
    fun costs() {
        for (item in pricing.getValue("cost").jsonArray) {
            val r = item.jsonArray
            val cost = Pricing.cost(
                r[0].model, inputTokens = r[1].jsonPrimitive.int, outputTokens = r[2].jsonPrimitive.int,
                cacheRead = r[3].jsonPrimitive.int, cacheWrite = r[4].jsonPrimitive.int, batch = r[5].jsonPrimitive.boolean,
            )
            assertEquals("cost$r", r[6].jsonPrimitive.double, cost, 0.0)
        }
        for (item in pricing.getValue("estimate").jsonArray) {
            val r = item.jsonArray
            val estimate = Pricing.estimate(
                r[0].model, inputTokens = r[1].jsonPrimitive.int, outputTokens = r[2].jsonPrimitive.int,
                cachedFraction = r[3].jsonPrimitive.double,
            )
            assertEquals("estimate$r", r[4].jsonPrimitive.double, estimate, 0.0)
        }
    }

    @Test
    fun costEstimates() {
        val snapshots = HashMap<String, ThreadSnapshot>()
        val rows = pricing.getValue("estimate_cost").jsonArray
        assertTrue(rows.size > 100)
        for (item in rows) {
            val o = item.jsonObject
            val thread = o.getValue("thread").jsonPrimitive.content
            val snapshot = snapshots.getOrPut(thread) {
                DigestJson.decodeFromJsonElement(ThreadSnapshot.serializer(), Parity.json("pipeline/snapshots/$thread.json"))
            }
            val options = DigestJson.decodeFromJsonElement(DigestOptions.serializer(), o.getValue("options"))
            val engine = o.getValue("engine").jsonPrimitive.content
            val result = estimateCost(snapshot, options, model = o.getValue("model").model, engineName = engine)
            val where = "estimate_cost($thread, ${o["options"]}, ${o["model"]}, $engine)"
            Parity.assertJsonEquals(o.getValue("result"), result, where)
            // Python's max(minutes, 15) is the int 15 in economy mode: the same JSON type here.
            val expected = o.obj("result").getValue("minutes").jsonPrimitive
            assertEquals(where, expected.content, result.getValue("minutes").jsonPrimitive.content)
        }
    }

    @Test
    fun priceOverrides() {
        val env = mutableMapOf("LISTENER_PRICE_OPUS" to " 1.5, 7 ", "LISTENER_PRICE_SONNET" to "bad", "LISTENER_PRICE_HAIKU" to "1,2,3")
        Pricing.environment = { env[it] }
        assertEquals(1.5 to 7.0, Pricing.prices("claude-test-model"))
        assertEquals(Pricing.PRICES["sonnet"], Pricing.prices("claude-test-sonnet")) // unreadable: the list price
        assertEquals(Pricing.PRICES["haiku"], Pricing.prices("claude-test-haiku"))
        assertEquals(0.0085, Pricing.cost("claude-test-model", inputTokens = 1000, outputTokens = 1000), 0.0)
    }

    @Test
    fun promptVersions() {
        val prompts = Parity.json("pipeline/prompts.json").jsonObject
        val versions = prompts.getValue("versions").jsonObject
        assertEquals(EFFORT.keys, versions.keys)
        for ((stage, version) in versions) assertEquals(stage, version.jsonPrimitive.content, promptVersion(stage))
        assertTrue(prompts["model"] !is JsonNull)
    }
}

private fun JsonObject.obj(key: String): JsonObject = getValue(key).jsonObject
