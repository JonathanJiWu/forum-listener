package app.forumlistener.digest.llm

import app.forumlistener.digest.Parity
import app.forumlistener.digest.pipeline.Analysis
import app.forumlistener.digest.pipeline.Case
import app.forumlistener.digest.pipeline.Events
import app.forumlistener.digest.pipeline.Pipeline
import app.forumlistener.digest.pipeline.RecordedSpeakable
import app.forumlistener.digest.pipeline.cleanDoc
import app.forumlistener.digest.pipeline.copyDoc
import app.forumlistener.digest.pipeline.encode
import app.forumlistener.digest.sha256Hex
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The whole pipeline with the real Claude engine, against a fake API that streams the answers Python's recording
 * engine gave (found by prompt hash): the aita case, then a section rewrite and a rebuilt script, as the phone
 * runs them. The model is looked up with the Models API, as on the phone, and extraction runs four calls at once.
 */
class ClaudeReplayTest {
    private lateinit var server: MockWebServer
    private val api = FakeClaude()
    private val case = Case("aita")
    private val calls = HashMap<String, ArrayDeque<JsonObject>>()
    private val unknown = CopyOnWriteArrayList<String>()

    @Before
    fun start() {
        RecordedSpeakable.install()
        for (call in case.calls) calls.getOrPut(call.getValue("prompt").jsonPrimitive.content) { ArrayDeque() }.addLast(call)
        api.fallback = ::replay
        server = MockWebServer()
        server.dispatcher = api
        server.start()
    }

    @After
    fun stop() {
        server.close()
    }

    private fun replay(body: JsonObject): MockResponse {
        val content = body.getValue("messages").jsonArray[0].jsonObject.getValue("content").jsonArray
        val stable = content[0].jsonObject.getValue("text").jsonPrimitive.content
        val variable = content[1].jsonObject.getValue("text").jsonPrimitive.content
        val call = synchronized(calls) {
            EFFORT.keys.firstNotNullOfOrNull { stage -> calls[sha256Hex(stage, stable, variable)]?.removeFirstOrNull() }
        }
        if (call == null) {
            unknown.add(variable.take(300))
            return apiError(400, "invalid_request_error", "No recorded answer for this prompt.")
        }
        val usage = call.getValue("usage").jsonObject
        fun tokens(key: String) = usage.getValue(key).jsonPrimitive.long
        return streamed(
            call.getValue("output").toString(),
            usage = apiUsage(
                input = tokens("input_tokens"), output = tokens("output_tokens"),
                cacheWrite = tokens("cache_write_tokens"), cacheRead = tokens("cache_read_tokens"),
            ),
        )
    }

    /** The doc without what depends on the engine's identity (the analysis cache key). */
    private fun comparable(doc: JsonObject) = JsonObject(doc - "analysis_key")

    @Test
    fun aitaThroughTheApi() {
        val engine = ClaudeEngine("test-key", baseUrl = server.url("/").toString())
        val snapshot = case.snapshot()
        val options = case.options()
        val events = Events()
        val (doc, analysis) = case.pipeline(engine, reporter = events.reporter(), concurrency = 4).run(snapshot, options)
        assertEquals("prompts the Python pipeline didn't send", emptyList<String>(), unknown)
        Parity.assertJsonEquals(comparable(case.data.getValue("doc").jsonObject), comparable(cleanDoc(doc)), "aita.doc")
        Parity.assertJsonEquals(case.data.getValue("analysis"), encode(Analysis.serializer(), analysis), "aita.analysis")
        assertEquals(1, api.listings.size)
        val runCalls = case.calls.count { it.getValue("phase").jsonPrimitive.content == "run" }
        assertEquals(runCalls, api.messages.size)
        assertTrue(api.messages.all { it.body!!.getValue("model").jsonPrimitive.content == TEST_MODEL })

        val edits = case.data.getValue("edits").jsonObject
        val doc2 = copyDoc(doc)
        val regenerate = edits.getValue("regenerate").jsonObject
        Pipeline(engine).regenerateSection(
            doc2, analysis, snapshot, options, regenerate.getValue("section").jsonPrimitive.content,
            regenerate.getValue("instruction").jsonPrimitive.content,
        )
        assertEquals(emptyList<String>(), unknown)
        Parity.assertJsonEquals(comparable(regenerate.getValue("doc").jsonObject), comparable(cleanDoc(doc2)), "aita.regenerate.doc")
        Pipeline(engine).rebuildScript(doc2, analysis, snapshot, options)
        assertEquals(emptyList<String>(), unknown)
        Parity.assertJsonEquals(
            comparable(edits.getValue("rebuild").jsonObject.getValue("doc").jsonObject), comparable(cleanDoc(doc2)), "aita.rebuild.doc",
        )
        val left = synchronized(calls) { calls.values.flatten().map { it.getValue("phase").jsonPrimitive.content } }
        assertEquals("only the recheck phase's judge call is left", listOf("recheck"), left)
    }
}
