package app.forumlistener.local

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.forumlistener.Contracts
import app.forumlistener.data.api.ApiJson
import app.forumlistener.data.api.BrowseStart
import app.forumlistener.data.api.Credentials
import app.forumlistener.data.api.DeviceList
import app.forumlistener.data.api.ErrorBody
import app.forumlistener.data.api.Job
import app.forumlistener.data.api.JobEnvelope
import app.forumlistener.data.api.ListenerApi
import app.forumlistener.data.api.MeResponse
import app.forumlistener.data.api.Progress
import app.forumlistener.data.api.ServerInfo
import app.forumlistener.data.api.ServerSettings
import app.forumlistener.ui.PlainBox
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Phone-only mode answers API v1 itself. These call it the way the app does (an OkHttp client
 * with the interceptor) and read the answers with the app's own models.
 */
@RunWith(AndroidJUnit4::class)
class LocalServerTest {
    private lateinit var context: Context
    private lateinit var root: File
    private lateinit var keys: ClaudeKeyStore
    private lateinit var voices: FakeVoices
    private lateinit var backend: LocalBackend
    private lateinit var http: OkHttpClient

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        root = File(context.filesDir, "local-test-${System.nanoTime()}")
        keys = ClaudeKeyStore(File(root, "claude-key"), PlainBox())
        voices = FakeVoices()
        backend = newBackend()
        http = OkHttpClient.Builder().addInterceptor(LocalInterceptor { backend.server }).readTimeout(5, TimeUnit.SECONDS).build()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun newBackend() =
        LocalBackend(context, keys, "9.9.9", deviceName = { "Pixel 9" }, voices = voices, root = File(root, "library"), startJobs = false)

    private fun call(method: String, path: String, body: String? = null, headers: Map<String, String> = emptyMap()): Response {
        val request = Request.Builder()
            .url(LocalMode.BASE_URL + "api/v1/" + path)
            .method(method, body?.toRequestBody("application/json".toMediaType()) ?: if (method in setOf("POST", "PUT", "PATCH")) ByteArray(0).toRequestBody(null) else null)
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .build()
        return http.newCall(request).execute()
    }

    private inline fun <reified T> get(path: String): T = decode(call("GET", path))

    private inline fun <reified T> decode(r: Response, status: Int = 200): T = r.use {
        val text = it.body.string()
        assertEquals(text, status, it.code)
        ApiJson.decodeFromString(text)
    }

    private fun detail(r: Response, status: Int): String = r.use {
        assertEquals(status, it.code)
        ApiJson.decodeFromString<ErrorBody>(it.body.string()).detail
    }

    @Test
    fun `it says who it is, and this phone is the only device`() {
        val info = get<ServerInfo>("info")
        assertEquals("forum-listener", info.app)
        assertEquals("9.9.9", info.version)
        assertEquals(1, info.api)
        assertEquals("this-phone", get<MeResponse>("me").device.id)
        val devices = get<DeviceList>("devices").devices
        assertEquals(listOf("Pixel 9"), devices.map { it.name })
        assertTrue(devices.single().current)
        assertEquals(404, call("DELETE", "devices/dv_other").code)
    }

    @Test
    fun `pairing is refused, and unpairing just says yes`() {
        assertTrue(detail(call("POST", "pair", """{"code": "12345678", "name": "x"}"""), 403).contains("on its own"))
        call("POST", "unpair").use { assertEquals(204, it.code) }
    }

    @Test
    fun `the app's client reads every answer with its own models`() = runBlocking {
        val api = ListenerApi(http, credentials = { Credentials(LocalMode.baseUrl, LocalMode.TOKEN) })
        assertEquals("forum-listener", api.info(LocalMode.baseUrl).app)
        assertEquals(0, api.library().items.size)
        assertEquals(0, api.jobs().size)
        assertEquals("android", api.settings().ttsEngine)
        assertTrue(api.browse().deepAnswers.isNotEmpty())
        assertNull(api.webUrl("/digests/dg_x"))
    }

    @Test
    fun `unknown paths are 404 and wrong methods 405`() {
        assertEquals("Not Found", detail(call("GET", "nothing-here"), 404))
        assertEquals(405, call("DELETE", "settings").use { it.code })
        assertEquals(405, call("POST", "library").use { it.code })
        assertEquals(404, call("GET", "digests/dg_missing").use { it.code })
        assertEquals(404, call("GET", "episodes/ep_missing").use { it.code })
        assertEquals(404, call("GET", "snapshots/sn_missing").use { it.code })
        assertEquals(404, call("GET", "jobs/job_missing").use { it.code })
        // Other hosts are not answered by the phone.
        assertFalse(LocalMode.isLocal("http://192.168.1.20:8000/"))
    }

    @Test
    fun `the Browse page has the same deep-answer picks as the server`() {
        val browse = get<BrowseStart>("browse")
        val expected = Contracts.json("api/browse.json")["deep_answers"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
        assertEquals(expected, browse.deepAnswers.map { it.name })
        val topics = Contracts.json("api/browse.json")["deep_answers"]!!.jsonArray.map { it.jsonObject["topic"]!!.jsonPrimitive.content }
        assertEquals(topics, browse.deepAnswers.map { it.topic })
    }

    @Test
    fun `favorite subreddits are cleaned, kept and checked`() {
        val saved = decode<BrowseStart>(call("PUT", "browse/favorites", """{"favorites": ["r/AskHistorians", "/r/askhistorians/", "AskEconomics"]}"""))
        assertEquals(listOf("AskHistorians", "AskEconomics"), saved.favorites)
        assertEquals(listOf("AskHistorians", "AskEconomics"), newBackend().services.favorites())
        assertTrue(detail(call("PUT", "browse/favorites", """{"favorites": ["not a name!"]}"""), 422).contains("isn't a subreddit name"))
    }

    @Test
    fun `settings show the phone's voices and save choices`() {
        val s = get<ServerSettings>("settings")
        assertEquals("android", s.tts)
        assertEquals("anthropic", s.llmEngine)
        assertFalse(s.hasApiKey)
        assertEquals(listOf("en-us-x-iol-local", "en-us-x-iom-local"), s.voices.map { it.name })
        assertEquals("en-us-x-iol-local", s.voice)
        assertEquals("en-us-x-iom-local", s.voiceB)
        assertEquals(5.0, s.maxCostUsd, 0.0)
        assertEquals("", s.feedUrl)

        val changed = decode<ServerSettings>(call("PATCH", "settings", """{"voice": "en-us-x-iom-local", "speed": 1.25, "max_cost_usd": "2.5"}"""))
        assertEquals("en-us-x-iom-local", changed.voice)
        assertEquals(1.25, changed.speed, 0.0)
        assertEquals(2.5, changed.maxCostUsd, 0.0)
        assertTrue(detail(call("PATCH", "settings", """{"speed": 5}"""), 422).contains("between 0.5 and 2"))
        assertTrue(detail(call("PATCH", "settings", """{"voice": "en-gb-x-nope"}"""), 422).contains("isn't a voice"))
        assertTrue(detail(call("PATCH", "settings", """{"llm": "heuristic"}"""), 422).contains("llm must be one of"))
        assertEquals(409, call("POST", "settings/voice-model", "{}").use { it.code })
    }

    @Test
    fun `the Claude key is reported once saved, and only keys that look right are taken`() {
        assertFalse(get<ServerSettings>("settings").hasApiKey)
        val bad = runCatching { keys.set("not-a-key") }
        assertTrue(bad.isFailure)
        keys.set("  sk-ant-api03-" + "x".repeat(60) + "  ")
        assertTrue(get<ServerSettings>("settings").hasApiKey)
        // A new process reads the saved key.
        val again = ClaudeKeyStore(File(root, "claude-key"), PlainBox())
        assertEquals("sk-ant-api03-" + "x".repeat(60), again.get())
        again.clear()
        assertNull(ClaudeKeyStore(File(root, "claude-key"), PlainBox()).get())
    }

    @Test
    fun `starting a digest without a key says where to add one`() {
        assertTrue(detail(call("POST", "snapshots/sn_x/digests", """{"options": {}}"""), 409).contains("Claude API key in Settings"))
    }

    @Test
    fun `a voice sample is a WAV file`() {
        call("GET", "settings/voice-preview?voice=en-us-x-iom-local&speed=1.5").use {
            assertEquals(200, it.code)
            assertEquals("audio/wav", it.header("Content-Type"))
            val bytes = it.body.bytes()
            assertEquals("RIFF", String(bytes, 0, 4))
            val (rate, samples) = AndroidSpeech.readWav(bytes)
            assertEquals(16_000, rate)
            assertTrue(samples.isNotEmpty())
        }
        assertEquals(422, call("GET", "settings/voice-preview?speed=9").use { it.code })
    }

    // ----------------------------------------------------------------- episodes
    private fun addEpisode(bytes: ByteArray): EpisodeRow {
        val row = EpisodeRow(
            id = "ep_test1", digestId = "dg_test1", digestVersion = 1, title = "A thread", audioFile = "episode.wav",
            durationS = 12.5, sizeBytes = bytes.size.toLong(), mime = "audio/wav", engine = "android", createdAt = "2026-12-14T10:00:00Z",
        )
        backend.store.episodeDir(row.id).mkdirs()
        File(backend.store.episodeDir(row.id), "episode.wav").writeBytes(bytes)
        backend.store.addEpisode(row, JsonObject(emptyMap()))
        return row
    }

    @Test
    fun `episode audio is served whole or in ranges, as players ask`() {
        val bytes = ByteArray(1000) { (it % 251).toByte() }
        addEpisode(bytes)
        call("GET", "episodes/ep_test1/audio").use {
            assertEquals(200, it.code)
            assertEquals("bytes", it.header("Accept-Ranges"))
            assertEquals("1000", it.header("Content-Length"))
            assertTrue(bytes.contentEquals(it.body.bytes()))
        }
        call("GET", "episodes/ep_test1/audio", headers = mapOf("Range" to "bytes=100-199")).use {
            assertEquals(206, it.code)
            assertEquals("bytes 100-199/1000", it.header("Content-Range"))
            assertTrue(bytes.copyOfRange(100, 200).contentEquals(it.body.bytes()))
        }
        call("GET", "episodes/ep_test1/audio", headers = mapOf("Range" to "bytes=900-")).use {
            assertEquals(206, it.code)
            assertEquals(100, it.body.bytes().size)
        }
        call("GET", "episodes/ep_test1/audio", headers = mapOf("Range" to "bytes=-10")).use {
            assertEquals("bytes 990-999/1000", it.header("Content-Range"))
        }
        call("GET", "episodes/ep_test1/audio", headers = mapOf("Range" to "bytes=5000-")).use {
            assertEquals(416, it.code)
            assertEquals("bytes */1000", it.header("Content-Range"))
        }
        assertEquals(File(backend.store.episodeDir("ep_test1"), "episode.wav"), backend.audioFile("ep_test1"))
    }

    @Test
    fun `listening progress is kept and clamped to the episode`() {
        addEpisode(ByteArray(10))
        val saved = decode<Progress>(call("PUT", "episodes/ep_test1/progress", """{"position_s": 30, "finished": false}"""))
        assertEquals(12.5, saved.positionS, 0.0)
        assertTrue(saved.finished)
        assertEquals(12.5, get<Progress>("episodes/ep_test1/progress").positionS, 0.0)
        assertEquals(422, call("PUT", "episodes/ep_test1/progress", """{"position_s": -1}""").use { it.code })
    }

    @Test
    fun `range headers are read like the server reads them`() {
        assertEquals(0L..99L, LocalServer.parseRange("bytes=0-99", 1000))
        assertEquals(500L..999L, LocalServer.parseRange("bytes=500-", 1000))
        assertEquals(500L..999L, LocalServer.parseRange("bytes=500-5000", 1000))
        assertEquals(900L..999L, LocalServer.parseRange("bytes=-100", 1000))
        assertEquals(0L..999L, LocalServer.parseRange("bytes=-5000", 1000))
        assertTrue(LocalServer.parseRange("bytes=1000-", 1000)!!.isEmpty())
        assertTrue(LocalServer.parseRange("bytes=20-10", 1000)!!.isEmpty())
        assertNull(LocalServer.parseRange("bytes=0-1,5-9", 1000))
        assertNull(LocalServer.parseRange("items=0-1", 1000))
        assertNull(LocalServer.parseRange("bytes=a-b", 1000))
    }

    // --------------------------------------------------------------------- jobs
    @Test
    fun `a queued job can be cancelled, and its events end`() {
        val id = backend.store.createJob("audio", "sn_x", JsonObject(emptyMap()), "dg_x")
        val queued = get<app.forumlistener.data.api.JobDetail>("jobs/$id")
        assertEquals("queued", queued.job.status)
        assertEquals("Waiting to start", queued.job.message)
        val cancelled = decode<JobEnvelope>(call("POST", "jobs/$id/cancel", "{}")).job
        assertEquals("cancelled", cancelled.status)
        assertTrue(cancelled.finished)

        val events = call("GET", "jobs/$id/events").use { it.body.string() }
        assertTrue(events, events.startsWith("retry: 2000\n\n"))
        val job = Regex("event: job\ndata: (.*)\n").find(events)!!.groupValues[1]
        assertEquals("cancelled", ApiJson.decodeFromString<Job>(job).status)
        assertTrue(events, events.trimEnd().endsWith("event: end\ndata: {}"))
    }

    @Test
    fun `job events stream log lines and states until the job ends`() {
        val id = backend.store.createJob("audio", "sn_x", JsonObject(emptyMap()), "dg_x")
        backend.store.claimNextJob()
        backend.store.addJobLog(id, "Recording the episode", stage = "audio")
        val response = call("GET", "jobs/$id/events")
        val source = response.body.source()
        assertEquals("retry: 2000", source.readUtf8LineStrict())
        assertEquals("", source.readUtf8LineStrict())
        assertTrue(source.readUtf8LineStrict().startsWith("id: "))
        assertEquals("event: log", source.readUtf8LineStrict())
        assertTrue(source.readUtf8LineStrict().contains("Recording the episode"))
        source.readUtf8LineStrict()
        assertEquals("event: job", source.readUtf8LineStrict())
        assertTrue(source.readUtf8LineStrict().contains("\"status\":\"running\""))
        source.readUtf8LineStrict()
        // The job finishes while the stream is open.
        backend.store.updateJob(id) { it.copy(status = "done", progress = 1.0, message = "Episode ready", finishedAt = "2026-12-14T10:00:00Z") }
        val rest = source.readUtf8()
        assertTrue(rest, rest.contains("\"status\":\"done\""))
        assertTrue(rest, rest.trimEnd().endsWith("event: end\ndata: {}"))
        response.close()
    }

    @Test
    fun `jobs that were running when the app stopped are queued again`() {
        val running = backend.store.createJob("audio", "sn_x", JsonObject(emptyMap()), "dg_x")
        backend.store.claimNextJob()
        val stopping = backend.store.createJob("script", "sn_x", JsonObject(emptyMap()), "dg_y")
        backend.store.claimNextJob()
        backend.store.requestCancel(stopping)
        backend.store.flush()
        val reopened = newBackend()
        assertEquals("queued", reopened.store.getJob(running)!!.status)
        assertEquals("Resuming after restart", reopened.store.getJob(running)!!.message)
        assertEquals("cancelled", reopened.store.getJob(stopping)!!.status)
    }

    @Test
    fun `the library is saved to disk and survives a restart`() {
        backend.store.setSetting("pref.speed", "1.5")
        val job = backend.store.createJob("digest", "sn_x", JsonObject(mapOf("length" to JsonPrimitive("quick"))))
        // Progress alone isn't written until the job's state changes (or the store is flushed).
        backend.store.updateJob(job, persist = false) { it.copy(progress = 0.5) }
        assertEquals(0.0, newBackend().store.getJob(job)!!.progress, 0.0)
        backend.store.flush()
        val reopened = newBackend()
        assertEquals("1.5", reopened.store.getSetting("pref.speed"))
        assertEquals(0.5, reopened.store.getJob(job)!!.progress, 0.0)
        assertEquals("quick", reopened.store.getJob(job)!!.options["length"]!!.jsonPrimitive.content)
    }

    @Test
    fun `an unreadable library file is set aside, not fatal`() {
        val dir = File(root, "broken")
        dir.mkdirs()
        File(dir, "db.json").writeText("{ not json")
        val store = LocalStore(dir)
        assertEquals(0, store.listJobs().size)
        assertNotNull(dir.listFiles()!!.firstOrNull { it.name.startsWith("db.unreadable-") })
    }

    @Test
    fun `library lists and searches digests, newest change first`() {
        val store = backend.store
        store.upsertThread("t1", "AskHistorians", "Why did Rome fall?", "https://www.reddit.com/r/AskHistorians/comments/t1/", "u1", 1.0)
        store.upsertThread("t2", "personalfinance", "Pay off a car loan early?", "https://www.reddit.com/r/personalfinance/comments/t2/", "u2", 2.0)
        for ((id, thread) in listOf("sn_1" to "t1", "sn_2" to "t2")) {
            store.addSnapshot(SnapshotRow(id, thread, "2026-12-0${id.last()}T10:00:00Z", "android_app", "full", null, 40, 40, 0, false, null, "2026-12-01T10:00:00Z"))
        }
        val first = store.createDigest("sn_1", "t1", null, "Why did Rome fall?", JsonObject(emptyMap()), "{}", "claude")
        store.createDigest("sn_2", "t2", null, "Pay off a car loan early?", JsonObject(emptyMap()), "{}", "claude")
        assertEquals(listOf("Pay off a car loan early?", "Why did Rome fall?"), store.listDigests().map { it.digest.title })
        assertEquals(listOf("Why did Rome fall?"), store.listDigests(query = "askhist").map { it.digest.title })
        store.deleteThread("t1")
        assertNull(store.getDigestRow(first))
        assertEquals(listOf("Pay off a car loan early?"), store.listDigests().map { it.digest.title })
    }
}
