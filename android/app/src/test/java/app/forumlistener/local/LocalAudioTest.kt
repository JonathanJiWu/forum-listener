package app.forumlistener.local

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.forumlistener.data.api.ApiJson
import app.forumlistener.data.api.Digest
import app.forumlistener.data.api.Episode
import app.forumlistener.data.api.JobDetail
import app.forumlistener.data.api.JobEnvelope
import app.forumlistener.digest.DigestJson
import app.forumlistener.digest.thread.ThreadSnapshot
import app.forumlistener.ui.PlainBox
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.jsonPrimitive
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
 * Recording an episode on the phone, from a digest the Python pipeline made (the parity fixtures), with
 * two stand-in voices: the episode, its chapters and transcript, the file, and cancelling part-way.
 */
@RunWith(AndroidJUnit4::class)
class LocalAudioTest {
    private lateinit var root: File
    private lateinit var voices: FakeVoices
    private lateinit var backend: LocalBackend
    private lateinit var http: OkHttpClient
    private val fixture = decodeDoc(File(Parity.dir, "types/aita_car.digest.json").readText())

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        root = File(context.filesDir, "local-audio-${System.nanoTime()}")
        voices = FakeVoices()
        backend = LocalBackend(
            context, ClaudeKeyStore(File(root, "claude-key"), PlainBox()), "9.9.9", deviceName = { "Pixel 9" },
            voices = voices, root = File(root, "library"), startJobs = false,
        )
        http = OkHttpClient.Builder().addInterceptor(LocalInterceptor { backend.server }).readTimeout(10, TimeUnit.SECONDS).build()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun call(method: String, path: String): Response = http.newCall(
        Request.Builder().url(LocalMode.BASE_URL + "api/v1/" + path)
            .method(method, if (method == "POST") ByteArray(0).toRequestBody(null) else null).build(),
    ).execute()

    private inline fun <reified T> decode(r: Response, status: Int = 200): T = r.use {
        val text = it.body.string()
        assertEquals(text, status, it.code)
        ApiJson.decodeFromString(text)
    }

    private fun seed(): String {
        val snapshot = DigestJson.decodeFromString(ThreadSnapshot.serializer(), File(Parity.dir, "types/aita_car.snapshot.json").readText())
        backend.services.storeSnapshot(snapshot)
        return backend.store.createDigest(
            snapshot.id, snapshot.post.id, null, fixture.thread.title, backend.engine.optionsJson(backend.engine.docOptions(fixture)),
            encodeDoc(fixture), fixture.engine,
        )
    }

    private fun startAudio(digestId: String) = decode<JobEnvelope>(call("POST", "digests/$digestId/audio"), 202).job

    @Test
    fun `a digest is recorded with the phone's voices`() {
        val digestId = seed()
        val job = startAudio(digestId)
        backend.jobs.runQueuedNow()
        val detail = decode<JobDetail>(call("GET", "jobs/${job.id}"))
        assertEquals(detail.logs.joinToString("\n") { it.message }, "done", detail.job.status)
        assertTrue(detail.logs.any { it.message.startsWith("Recorded ") })

        val episodeId = detail.job.result["episode_id"]!!.jsonPrimitive.content
        val episode = decode<Episode>(call("GET", "episodes/$episodeId"))
        val script = fixture.script!!
        assertEquals(digestId, episode.digestId)
        assertEquals(script.chapters.map { it.title }, episode.chapters.map { it.title })
        assertTrue(episode.chapters.zipWithNext().all { (a, b) -> a.start < b.start })
        val spoken = episode.transcript.flatMap { chapter -> chapter.paragraphs.flatMap { it.sentences } }
        assertEquals(script.chapters.sumOf { c -> c.segments.sumOf { it.sentences.size } }, spoken.size)
        assertTrue(spoken.zipWithNext().all { (a, b) -> a.start <= b.start && a.end <= b.start + 1e-6 })
        assertEquals(episode.durationS, spoken.last().end, 3.0)
        // Two hosts, two voices; host B speaks with the second one.
        assertEquals(setOf("en-us-x-iol-local", "en-us-x-iom-local"), episode.voices.map { it.voice }.toSet())
        assertEquals("android", episode.engine)

        // Robolectric has no AAC encoder, so the WAV stays; on a phone it becomes audio/mp4.
        assertEquals("audio/wav", episode.mime)
        call("GET", "episodes/$episodeId/audio").use {
            assertEquals(200, it.code)
            assertEquals("audio/wav", it.header("Content-Type"))
            val bytes = it.body.bytes()
            assertEquals(episode.sizeBytes, bytes.size.toLong())
            assertEquals("RIFF", String(bytes, 0, 4, Charsets.US_ASCII))
            // 16-bit mono at the voices' rate: the length matches the duration.
            assertEquals(episode.durationS, (bytes.size - 44) / 2.0 / voices.sampleRate, 0.05)
        }
        assertEquals(episodeId, decode<Digest>(call("GET", "digests/$digestId")).episode?.id)
    }

    @Test
    fun `cancelling a recording leaves nothing behind`() {
        val digestId = seed()
        val job = startAudio(digestId)
        voices.onSpeak = { n ->
            if (n == 3) backend.store.requestCancel(job.id)
            if (n >= 3) Thread.sleep(120) // so the runner's next look at the job comes before the end
        }
        backend.jobs.runQueuedNow()
        val detail = decode<JobDetail>(call("GET", "jobs/${job.id}"))
        assertEquals("cancelled", detail.job.status)
        assertTrue(voices.spoken < fixture.script!!.chapters.sumOf { c -> c.segments.sumOf { it.sentences.size } })
        assertTrue(backend.store.listEpisodes(digestId).isEmpty())
        val media = backend.store.episodeDir("ep_x").parentFile!!
        assertTrue(media.listFiles().orEmpty().isEmpty())
        assertEquals(null, decode<Digest>(call("GET", "digests/$digestId")).episode)
    }
}
