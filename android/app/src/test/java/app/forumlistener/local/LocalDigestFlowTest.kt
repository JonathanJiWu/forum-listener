package app.forumlistener.local

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.forumlistener.data.api.ApiJson
import app.forumlistener.data.api.Digest
import app.forumlistener.data.api.EditResponse
import app.forumlistener.data.api.Episode
import app.forumlistener.data.api.JobDetail
import app.forumlistener.data.api.JobEnvelope
import app.forumlistener.data.api.Library
import app.forumlistener.digest.DigestJson
import app.forumlistener.digest.pyRound
import app.forumlistener.digest.thread.ThreadSnapshot
import app.forumlistener.ui.PlainBox
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import mockwebserver3.MockWebServer
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A whole digest made on the phone, through its own API, the way the app asks for one: the Claude API is
 * a stand-in that answers with what the Python pipeline's recording engine answered for the same prompt
 * (the "aita" case of tools/parity_pipeline.py). The digest the phone stores must be the one the Python
 * pipeline made, then the section rewrite and the rebuilt script must match too, and the approved digest
 * must become an episode.
 */
@RunWith(AndroidJUnit4::class)
class LocalDigestFlowTest {
    private val case = Parity.json("pipeline/cases/aita.json")
    private val edits = case["edits"]!!.jsonObject
    private val key = "sk-ant-api03-replay-" + "x".repeat(24)
    private lateinit var root: File
    private lateinit var replay: ReplayClaude
    private lateinit var claude: MockWebServer
    private lateinit var voices: FakeVoices
    private lateinit var backend: LocalBackend
    private lateinit var http: OkHttpClient

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        root = File(context.filesDir, "local-flow-${System.nanoTime()}")
        val keys = ClaudeKeyStore(File(root, "claude-key"), PlainBox()).apply { set(key) }
        replay = ReplayClaude(case)
        claude = MockWebServer()
        claude.dispatcher = replay
        claude.start()
        voices = FakeVoices()
        backend = LocalBackend(
            context, keys, "9.9.9", deviceName = { "Pixel 9" }, voices = voices, root = File(root, "library"),
            claudeBaseUrl = claude.url("/").toString(), startJobs = false,
        )
        http = OkHttpClient.Builder().addInterceptor(LocalInterceptor { backend.server }).readTimeout(10, TimeUnit.SECONDS).build()
    }

    @After
    fun tearDown() {
        claude.close()
        root.deleteRecursively()
    }

    private fun call(method: String, path: String, body: String? = null): Response {
        val request = Request.Builder()
            .url(LocalMode.BASE_URL + "api/v1/" + path)
            .method(method, body?.toRequestBody("application/json".toMediaType()) ?: if (method == "POST") ByteArray(0).toRequestBody(null) else null)
            .build()
        return http.newCall(request).execute()
    }

    private inline fun <reified T> decode(r: Response, status: Int = 200): T = r.use {
        val text = it.body.string()
        assertEquals(text, status, it.code)
        ApiJson.decodeFromString(text)
    }

    private inline fun <reified T> get(path: String): T = decode(call("GET", path))

    /** Runs the queued jobs on this thread; [jobId] must have finished well. */
    private fun runJob(jobId: String): JobDetail {
        backend.jobs.runQueuedNow()
        val detail = get<JobDetail>("jobs/$jobId")
        val log = detail.logs.joinToString("\n") { "${it.level}: ${it.message}" }
        assertEquals("Prompts the Python pipeline never sent: ${replay.unknown}", emptyList<String>(), replay.unknown.toList())
        assertEquals(log, "done", detail.job.status)
        return detail
    }

    private fun storedDoc(digestId: String) = Json.parseToJsonElement(encodeDoc(backend.services.loadDigest(digestId).second))

    /** The digest as the Python pipeline left it, without what depends on the clock or on the engine's version. */
    private fun assertSameDoc(expected: kotlinx.serialization.json.JsonElement, actual: kotlinx.serialization.json.JsonElement) {
        val drop = setOf("created_at", "checked_at", "analysis_key")
        assertEquals(Parity.normalized(expected, drop).toString(), Parity.normalized(actual, drop).toString())
    }

    private fun makeDigest(): String {
        val snapshot = DigestJson.decodeFromString(ThreadSnapshot.serializer(), File(Parity.dir, "pipeline/snapshots/aita_car.json").readText())
        backend.services.storeSnapshot(snapshot)
        val body = buildJsonObject { put("options", case["options"]!!.jsonObject) }.toString()
        val job = decode<JobEnvelope>(call("POST", "snapshots/${snapshot.id}/digests", body), 202).job
        assertEquals("queued", job.status)
        val done = runJob(job.id)
        return done.job.digestId ?: done.job.result["digest_id"]!!.jsonPrimitive.content
    }

    @Test
    fun `a digest made on the phone is the one the server makes`() {
        val digestId = makeDigest()
        assertSameDoc(case["doc"]!!, storedDoc(digestId))

        // Every call went to the Claude API with the user's key and the server's request settings.
        val runStages = case["calls"]!!.jsonArray.map { it.jsonObject }.filter { it["phase"]!!.jsonPrimitive.content == "run" }
            .map { it["stage"]!!.jsonPrimitive.content }
        assertEquals(runStages.sorted(), replay.stages.sorted())
        for (h in replay.headers) {
            // The SDK's headers, as the server sends them: the key as a Bearer token, and an API version.
            assertEquals("Bearer $key", h["authorization"])
            assertTrue(h["anthropic-version"].orEmpty().isNotEmpty())
            assertTrue(h["anthropic-beta"].orEmpty(), h["anthropic-beta"].orEmpty().contains("server-side-fallback"))
        }
        for (r in replay.requests) {
            assertEquals("claude-test-model", r["model"]!!.jsonPrimitive.content)
            assertEquals("adaptive", r["thinking"]!!.jsonObject["type"]!!.jsonPrimitive.content)
            assertEquals("json_schema", r["output_config"]!!.jsonObject["format"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        }

        // The app reads it with its own models: held for review (this case always asks), with its cost.
        val digest = get<Digest>("digests/$digestId")
        assertEquals("review", digest.status)
        assertTrue(digest.heldForReview)
        assertEquals(case["doc"]!!.jsonObject["sections"]!!.jsonArray.size, digest.sections.size)
        // Rounded to 4 places, as the server's API shows it.
        val cost = case["doc"]!!.jsonObject["cost"]!!.jsonObject["usd"]!!.jsonPrimitive.content.toDouble()
        assertEquals(pyRound(cost, 4), digest.costUsd, 1e-9)
        val library = get<Library>("library")
        assertEquals(listOf(digestId), library.items.map { it.id })
    }

    @Test
    fun `a section rewrite and a rebuilt script match the server's`() {
        val digestId = makeDigest()
        val regenerate = edits["regenerate"]!!.jsonObject
        val body = buildJsonObject {
            put("section_id", regenerate["section"]!!.jsonPrimitive.content)
            put("instruction", regenerate["instruction"]!!.jsonPrimitive.content)
        }.toString()
        val rewrite = decode<JobEnvelope>(call("POST", "digests/$digestId/rewrite", body), 202).job
        runJob(rewrite.id)
        assertSameDoc(regenerate["doc"]!!, storedDoc(digestId))

        val rebuild = decode<JobEnvelope>(call("POST", "digests/$digestId/script"), 202).job
        runJob(rebuild.id)
        assertSameDoc(edits["rebuild"]!!.jsonObject["doc"]!!, storedDoc(digestId))
        assertEquals(3, get<Digest>("digests/$digestId").currentVersion)
    }

    @Test
    fun `an approved digest becomes an episode, and edits are checked again`() {
        val digestId = makeDigest()
        val digest = get<Digest>("digests/$digestId")

        // An edit is checked by code (no Claude call) and saved as a new version.
        val sentence = digest.sections.flatMap { s -> s.points.flatMap { it.sentences } }.first { it.cites.isNotEmpty() }
        val claudeCalls = replay.requests.size
        val edit = buildJsonObject {
            put("action", "edit_sentence"); put("sentence_id", sentence.id); put("text", sentence.raw.ifEmpty { sentence.text })
            put("base_version", digest.currentVersion)
        }.toString()
        val edited = decode<EditResponse>(call("POST", "digests/$digestId/edits", edit))
        assertTrue(edited.checked)
        assertEquals(digest.currentVersion + 1, edited.digest.currentVersion)
        assertEquals(claudeCalls, replay.requests.size)

        // Approving it records the episode with the phone's voices: two hosts, so both voices speak.
        val audio = decode<JobEnvelope>(call("POST", "digests/$digestId/audio", """{"approve": true}"""), 202).job
        val done = runJob(audio.id)
        val episodeId = done.job.result["episode_id"]!!.jsonPrimitive.content
        val episode = get<Episode>("episodes/$episodeId")
        assertEquals(digestId, episode.digestId)
        assertTrue(episode.durationS > 1)
        assertTrue(episode.chapters.size >= 2)
        assertTrue(episode.transcript.isNotEmpty())
        assertEquals(setOf("en-us-x-iol-local", "en-us-x-iom-local"), episode.voices.map { it.voice }.toSet())
        // Robolectric has no AAC encoder, so the recording stays WAV.
        assertEquals("audio/wav", episode.mime)
        call("GET", "episodes/$episodeId/audio").use {
            assertEquals(200, it.code)
            val bytes = it.body.bytes()
            assertEquals(episode.sizeBytes, bytes.size.toLong())
            assertEquals("RIFF", String(bytes, 0, 4, Charsets.US_ASCII))
        }
        assertEquals("ready", get<Digest>("digests/$digestId").status)
        assertEquals(episodeId, get<Digest>("digests/$digestId").episode?.id)

        // The Markdown export has the digest's title and its sections.
        val markdown = call("GET", "digests/$digestId/export.md").use { it.body.string() }
        assertTrue(markdown.contains(digest.title))
        assertTrue(digest.sections.all { markdown.contains(it.title) })
    }
}
