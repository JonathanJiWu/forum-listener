package app.forumlistener.digest.llm

import app.forumlistener.digest.DigestJson
import app.forumlistener.digest.Parity
import app.forumlistener.digest.schema.JudgeOutput
import java.time.Duration
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * The Claude engine against a fake API (no network): the requests it sends, how it reads streamed answers, its
 * retries, and how it picks a model. The full request of every kind of call is compared with what the Python
 * engine sends (the "params" Python stored in the smoke case).
 */
class ClaudeEngineTest {
    private lateinit var server: MockWebServer
    private val api = FakeClaude()

    @Before
    fun start() {
        server = MockWebServer()
        server.dispatcher = api
        server.start()
    }

    @After
    fun stop() {
        server.close()
    }

    private fun engine(model: String? = TEST_MODEL, baseUrl: String = server.url("/").toString()) =
        ClaudeEngine("test-key", modelOverride = model, baseUrl = baseUrl)

    private val verdicts = """{"verdicts":[{"sentence_id":"d1","label":"supported","reason":"It says so."}]}"""
    private val prompt = "<stable>the thread</stable>" to "<variable>the sentences</variable>"

    private fun judge(engine: ClaudeEngine = engine()): Pair<JudgeOutput, Usage> = engine.call("judge", prompt, OutputSchema.JUDGE)

    private fun <T> encodeOutput(schema: OutputSchema<T>, value: Any?): JsonElement {
        @Suppress("UNCHECKED_CAST")
        return DigestJson.encodeToJsonElement(schema.serializer, value as T)
    }

    private fun schemaFor(stage: String): OutputSchema<*> = when (stage) {
        "extract" -> OutputSchema.EXTRACTION
        "consolidate", "merge" -> OutputSchema.CONSOLIDATION
        "write", "section" -> OutputSchema.DIGEST
        "script" -> OutputSchema.SCRIPT
        "judge" -> OutputSchema.JUDGE
        "revise" -> OutputSchema.REVISE
        else -> error(stage)
    }

    private inline fun <reified E : Throwable> assertThrows(block: () -> Unit): E {
        try {
            block()
        } catch (e: Throwable) {
            if (e is E) return e
            throw AssertionError("Expected ${E::class.simpleName}, got $e", e)
        }
        fail("Expected ${E::class.simpleName}, but nothing was thrown")
        throw IllegalStateException()
    }

    // ------------------------------------------------------------- requests
    @Test
    fun everyKindOfRequestMatchesPython() {
        val case = Parity.json("pipeline/cases/smoke.json").jsonObject
        val calls = case.getValue("calls").jsonArray.map { it.jsonObject }.filter { "params" in it }
        val variants = calls.map { it.getValue("variant").jsonPrimitive.content }.toSet()
        assertEquals(
            setOf(
                "extract", "extract+context", "extract+feedback", "consolidate+group", "consolidate+feedback+group", "merge",
                "write", "script", "judge", "revise", "section",
            ),
            variants,
        )
        val engine = engine()
        for (call in calls) {
            val variant = call.getValue("variant").jsonPrimitive.content
            val stage = call.getValue("stage").jsonPrimitive.content
            val params = call.getValue("params").jsonObject
            val body = params.getValue("body").jsonObject
            val content = body.getValue("messages").jsonArray[0].jsonObject.getValue("content").jsonArray
            val stable = content[0].jsonObject.getValue("text").jsonPrimitive.content
            val variable = content[1].jsonObject.getValue("text").jsonPrimitive.content
            api.answer(streamed(call.getValue("output").toString()))

            val schema = schemaFor(stage)
            val (output, _) = engine.call(stage, stable to variable, schema)

            val sent = api.messages.last()
            assertEquals("/v1/messages", sent.path)
            Parity.assertJsonEquals(body, JsonObject(sent.body!! - "stream"), "$variant.body")
            val betas = sent.headers.getValue("anthropic-beta").split(",").map { it.trim() }
            for (beta in params.getValue("betas").jsonArray) assertTrue(variant, beta.jsonPrimitive.content in betas)
            Parity.assertJsonEquals(call.getValue("output"), encodeOutput(schema, output), "$variant.output")
        }
        assertEquals(calls.size, api.messages.size)
        assertTrue("no model lookup with a model set", api.listings.isEmpty())
    }

    @Test
    fun headersAndStreaming() {
        api.answer(streamed(verdicts))
        judge()
        val sent = api.messages.single()
        assertEquals("POST", sent.method)
        // The SDK's headers, as the server's Python SDK sends them: the key once, as a Bearer token, and one version.
        assertEquals("Bearer test-key", sent.headers["authorization"])
        assertNull(sent.headers.toString(), sent.headers["x-api-key"])
        assertTrue(sent.headers.toString(), sent.headers["anthropic-version"].orEmpty().matches(Regex("\\d{4}-\\d{2}-\\d{2}")))
        assertEquals(FALLBACK_BETA, sent.headers["anthropic-beta"])
        assertEquals("text/event-stream", sent.headers["accept"])
        assertTrue(sent.headers.getValue("content-type").startsWith("application/json"))
        val body = sent.body!!
        assertEquals(JsonPrimitive(true), body["stream"])
        assertEquals(JsonPrimitive("default"), body["fallbacks"])
        assertEquals(JsonPrimitive(TEST_MODEL), body["model"])
        assertEquals(16000, body.getValue("max_tokens").jsonPrimitive.int)
        assertEquals("""{"type":"adaptive"}""", body.getValue("thinking").toString())
        val output = body.getValue("output_config").jsonObject
        assertEquals("medium", output.getValue("effort").jsonPrimitive.content)
        assertEquals("json_schema", output.getValue("format").jsonObject.getValue("type").jsonPrimitive.content)
        Parity.assertJsonEquals(OutputSchema.JUDGE.tree, output.getValue("format").jsonObject.getValue("schema"), "schema")
        val system = body.getValue("system").jsonArray.single().jsonObject
        assertEquals(systemPrompt("judge"), system.getValue("text").jsonPrimitive.content)
        assertEquals("""{"type":"ephemeral"}""", system.getValue("cache_control").toString())
        val message = body.getValue("messages").jsonArray.single().jsonObject
        assertEquals("user", message.getValue("role").jsonPrimitive.content)
        val blocks = message.getValue("content").jsonArray.map { it.jsonObject }
        assertEquals(listOf(prompt.first, prompt.second), blocks.map { it.getValue("text").jsonPrimitive.content })
        assertEquals("""{"type":"ephemeral"}""", blocks[0].getValue("cache_control").toString())
        assertTrue("the variable part isn't cached", "cache_control" !in blocks[1])
        assertTrue("no sampling parameters", listOf("temperature", "top_p", "top_k").none { it in body })
    }

    @Test
    fun baseUrlWithOrWithoutSlash() {
        val root = server.url("/").toString()
        for (base in listOf(root, root.trimEnd('/'))) {
            api.answer(streamed(verdicts))
            judge(engine(baseUrl = base))
            assertEquals(base, "/v1/messages", api.messages.last().path)
        }
        api.answer(streamed(verdicts))
        judge(engine(baseUrl = server.url("/proxy/").toString()))
        assertEquals("/proxy/v1/messages", api.messages.last().path)
    }

    @Test
    fun readsTheTextBlocksAndTheUsage() {
        api.answer(streamed(verdicts, usage = apiUsage(input = 1000, output = 2000, cacheWrite = 3000, cacheRead = 4000)))
        val (output, usage) = judge()
        assertEquals("supported", output.verdicts.single().label)
        assertEquals(TEST_MODEL, usage.model)
        assertEquals(1000, usage.inputTokens)
        assertEquals(2000, usage.outputTokens)
        assertEquals(3000, usage.cacheWriteTokens)
        assertEquals(4000, usage.cacheReadTokens)
        val price = Pricing.cost(TEST_MODEL, inputTokens = 1000, outputTokens = 2000, cacheRead = 4000, cacheWrite = 3000)
        assertEquals(price, usage.costUsd, 0.0)
        assertTrue(usage.durationMs >= 0)
        assertNull(usage.note)
    }

    @Test
    fun aLongAnswerInManyPieces() {
        val many = (1..400).joinToString(",") { """{"sentence_id":"d$it","label":"supported","reason":"Reason number $it."}""" }
        api.answer(streamed("""{"verdicts":[$many]}"""))
        assertEquals(400, judge().first.verdicts.size)
    }

    // -------------------------------------------------------------- retries
    @Test
    fun aRefusalIsRetriedOnTheRecommendedModel() {
        val details = obj(
            "type" to "refusal", "category" to "cyber", "explanation" to "Not this one.", "recommended_model" to "claude-test-model-2",
        )
        api.answer(streamed(null, stopReason = "refusal", stopDetails = details))
        api.answer(streamed(verdicts, model = "claude-test-model-2"))
        val (output, usage) = judge()
        assertEquals(1, output.verdicts.size)
        assertEquals("claude-test-model-2", usage.model)
        assertEquals(listOf(TEST_MODEL, "claude-test-model-2"), api.messages.map { it.body!!.getValue("model").jsonPrimitive.content })
    }

    @Test
    fun aSecondRefusalIsAnError() {
        val details = obj("type" to "refusal", "category" to "bio", "explanation" to "Still no.", "recommended_model" to "claude-test-model-2")
        api.answer(streamed(null, stopReason = "refusal", stopDetails = details))
        api.answer(streamed(null, stopReason = "refusal", stopDetails = details))
        val error = assertThrows<RefusalError> { judge() }
        assertEquals("judge", error.stage)
        assertEquals("bio", error.category)
        assertEquals("Still no.", error.explanation)
        assertEquals("The model declined the judge step (bio). Still no.", error.message)
        assertEquals(2, api.messages.size)
    }

    @Test
    fun aRefusalWithoutARecommendation() {
        api.answer(streamed(null, stopReason = "refusal", stopDetails = obj("type" to "refusal", "category" to null, "explanation" to null)))
        val error = assertThrows<RefusalError> { judge() }
        assertNull(error.category)
        assertEquals("The model declined the judge step. This can happen with threads about sensitive topics.", error.message)
        api.answer(streamed(null, stopReason = "refusal"))
        assertThrows<RefusalError> { judge() }
        assertEquals(2, api.messages.size)
    }

    @Test
    fun aTruncatedAnswerGetsMoreTokens() {
        api.answer(streamed("""{"verdicts":[{"sentence_id":"d1","lab""", stopReason = "max_tokens"))
        api.answer(streamed(verdicts))
        assertEquals(1, judge().first.verdicts.size)
        assertEquals(listOf(16000, 32000), api.messages.map { it.body!!.getValue("max_tokens").jsonPrimitive.int })
    }

    @Test
    fun theTokenBudgetStopsAtTheCeiling() {
        repeat(3) { api.answer(streamed("{", stopReason = "max_tokens")) }
        val error = assertThrows<EngineError> { judge() }
        assertEquals("The judge output was too long even with 64000 tokens.", error.message)
        assertEquals(listOf(16000, 32000, 64000), api.messages.map { it.body!!.getValue("max_tokens").jsonPrimitive.int })
    }

    @Test
    fun unusableAnswersAreRetried() {
        api.answer(streamed("Sorry, here is some prose instead of JSON."))
        api.answer(streamed("""{"verdicts":[{"sentence_id":"d1","label":"maybe","reason":""}]}""")) // not a label
        api.answer(streamed(verdicts))
        assertEquals("supported", judge().first.verdicts.single().label)
        assertEquals(3, api.messages.size)
    }

    @Test
    fun threeUnusableAnswersAreAnError() {
        api.answer(streamed(null)) // only thinking: an empty answer
        api.answer(streamed("   "))
        api.answer(streamed("""{"verdicts":[{"sentence_id":"d1","reason":"no label"}]}"""))
        val error = assertThrows<EngineError> { judge() }
        assertTrue(error.message!!, error.message!!.startsWith("The judge step returned unusable output: "))
        assertTrue(error.message!!, "label" in error.message!!)
        assertEquals(3, api.messages.size)
    }

    @Test
    fun anApiErrorIsAnEngineError() {
        api.answer(apiError(400, "invalid_request_error", "Something is wrong with the request."))
        val error = assertThrows<EngineError> { judge() }
        assertTrue(error.message!!, error.message!!.startsWith("The judge call failed: "))
        assertTrue(error.message!!, "Something is wrong with the request." in error.message!!)
        assertEquals(1, api.messages.size) // a 400 isn't retried
    }

    @Test
    fun overloadedIsRetriedByTheClient() {
        api.answer(apiError(529, "overloaded_error", "Overloaded", "retry-after-ms" to "10"))
        api.answer(streamed(verdicts))
        assertEquals(1, judge().first.verdicts.size)
        assertEquals(2, api.messages.size)
    }

    @Test
    fun aBlankKeyIsRefused() {
        val error = assertThrows<EngineError> { ClaudeEngine("  ") }
        assertEquals("No Claude API key was given.", error.message)
    }

    @Test
    fun longCallsDontTimeOut() {
        assertEquals(Duration.ofHours(1), ClaudeEngine.LONG_CALLS.request())
        assertEquals(Duration.ofMinutes(10), ClaudeEngine.LONG_CALLS.read())
    }

    // --------------------------------------------------------------- models
    @Test
    fun theNewestOpusModelIsUsed() {
        api.models = listOf(
            listOf(
                modelInfo("claude-test-sonnet", "Claude Test Sonnet", "2026-05-01T00:00:00Z"),
                modelInfo("claude-test-opus-old", "Claude Test Opus (old)", "2025-01-01T00:00:00Z"),
            ),
            listOf(
                modelInfo("claude-test-model", "Claude Test Opus", "2026-03-01T00:00:00Z"),
                modelInfo("claude-test-other", "Claude Test Opus", "2026-03-01T00:00:00Z"), // as new: the first wins
                modelInfo("claude-test-haiku", "Claude Test Haiku", "2026-06-01T00:00:00Z"),
            ),
        )
        val engine = engine(model = null)
        assertEquals(TEST_MODEL, engine.model("extract"))
        assertEquals(TEST_MODEL, engine.model("write"))
        assertEquals(2, api.listings.size) // both pages, once
        assertTrue(api.listings[0].query!!, "limit=100" in api.listings[0].query!!)
        assertTrue(api.listings[1].query!!, "after_id=claude-test-opus-old" in api.listings[1].query!!)
        assertEquals("Bearer test-key", api.listings[0].headers["authorization"])
        assertNull(api.listings[0].headers["x-api-key"])
        assertTrue(api.listings[0].headers["anthropic-version"].orEmpty().matches(Regex("\\d{4}-\\d{2}-\\d{2}")))
        assertNull("the listing sends no beta", api.listings[0].headers["anthropic-beta"])

        api.answer(streamed(verdicts))
        judge(engine)
        assertEquals(TEST_MODEL, api.messages.single().body!!.getValue("model").jsonPrimitive.content)
        assertEquals(2, api.listings.size)
        val identity = engine.identity("write")
        assertEquals(
            obj("engine" to "claude", "model" to TEST_MODEL, "effort" to "high", "prompt" to promptVersion("write")),
            identity,
        )
    }

    @Test
    fun opusInTheDisplayNameCounts() {
        api.models = listOf(
            listOf(
                modelInfo("claude-test-x2", "Claude Test X2", "2026-09-01T00:00:00Z"),
                modelInfo("claude-test-x1", "Claude Test Opus X1", "2026-02-01T00:00:00Z"),
            ),
        )
        assertEquals("claude-test-x1", engine(model = null).model("judge"))
    }

    @Test
    fun withoutOpusTheNewestModel() {
        api.models = listOf(
            listOf(
                modelInfo("claude-test-sonnet", "Claude Test Sonnet", "2026-05-01T00:00:00Z"),
                modelInfo("claude-test-haiku", "Claude Test Haiku", "2026-06-01T00:00:00Z"),
            ),
        )
        assertEquals("claude-test-haiku", engine(model = null).model("judge"))
    }

    @Test
    fun noModels() {
        api.models = listOf(emptyList())
        val error = assertThrows<EngineError> { engine(model = null).model("judge") }
        assertEquals("No models are available for this API key.", error.message)
    }

    @Test
    fun aKeyThatCantListModels() {
        api.modelsError = apiError(401, "authentication_error", "invalid x-api-key")
        val error = assertThrows<EngineError> { judge(engine(model = null)) }
        assertTrue(error.message!!, error.message!!.startsWith("Couldn't list models with this API key: "))
        assertTrue(api.messages.isEmpty())
    }

    @Test
    fun theOverrideWins() {
        val engine = engine(model = "claude-test-chosen")
        assertEquals("claude-test-chosen", engine.model("extract"))
        api.answer(streamed(verdicts, model = "claude-test-chosen"))
        judge(engine)
        assertEquals("claude-test-chosen", api.messages.single().body!!.getValue("model").jsonPrimitive.content)
        assertTrue(api.listings.isEmpty())
        assertEquals("claude-test-chosen", modelFor("extract", "claude-test-chosen"))
        assertEquals("opus", Pricing.family(modelFor("extract")))
    }
}
