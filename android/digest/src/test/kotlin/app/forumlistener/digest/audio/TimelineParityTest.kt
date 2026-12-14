package app.forumlistener.digest.audio

import app.forumlistener.digest.Parity
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * renderEpisode() with the tone engine gives what listener/audio/assemble.render_episode() gives with
 * Python's tone engine (fixtures: tools/parity_speech.py): the same sentence and chapter times to the sample,
 * the same transcript files, the same speech level and gain, and the same 16-bit samples, which Python
 * hands to ffmpeg and this writes as the WAV.
 */
class TimelineParityTest {
    @Test
    fun testAudioEpisode() = check("test_audio")

    @Test
    fun testAudioEpisodeAtSpeed1_1() = check("test_audio_speed_1_1")

    @Test
    fun shortEpisodeWithoutChimes() = check("short")

    @Test
    fun oddShapes() = check("odd")

    @Test
    fun goldenLoanVsInvest() = check("golden_pf_loan_vs_invest")

    @Test
    fun goldenSmallSmoke() = check("golden_small_smoke")

    @Test
    fun everyTimelineFixtureIsChecked() {
        val names = Parity.file("speech").listFiles().orEmpty().map { it.name }
            .filter { it.startsWith("timeline_") && it.endsWith(".json") }
            .map { it.removePrefix("timeline_").removeSuffix(".json") }.toSet()
        assertEquals(CHECKED, names)
    }

    private fun check(name: String) {
        val doc = Parity.json("speech/timeline_$name.json").jsonObject
        val spec = specOf(doc.getValue("spec").jsonObject)
        val expected = doc.getValue("result").jsonObject
        val outDir = Files.createTempDirectory("timeline").toFile()
        try {
            val calls = ArrayList<Triple<Int, Int, String>>()
            val (result, stats) = renderEpisodeWithStats(spec, outDir, ToneSynthesizer(), "episode",
                { done, total, message -> calls.add(Triple(done, total, message)) }, { false })

            assertEquals(expected.getValue("sentences").jsonArray.map { AudioParityTest.sentenceTiming(it.jsonObject) },
                result.sentences)
            assertEquals(expected.getValue("chapters").jsonArray.map { AudioParityTest.chapterMark(it.jsonObject) },
                result.chapters)
            assertEquals(expected.getValue("duration_s").jsonPrimitive.double, result.durationS, 0.0)
            assertEquals(expected.getValue("engine").jsonPrimitive.content, result.engine)
            assertEquals(expected.getValue("voices").jsonObject.map { it.key to it.value.jsonPrimitive.content },
                result.voices.map { it.key to it.value })
            assertEquals(expected.getValue("synth_calls").jsonPrimitive.int, result.cacheHits + result.cacheMisses)

            val progress = expected.getValue("progress").jsonArray.map {
                val (done, total, message) = it.jsonArray
                Triple(done.jsonPrimitive.int, total.jsonPrimitive.int, message.jsonPrimitive.content)
            }
            assertEquals(progress, calls.dropLast(1))  // Python's last call is about ffmpeg
            val total = result.sentences.size
            assertEquals(Triple(total, total, "Writing the WAV file"), calls.last())

            assertEquals(expected.getValue("vtt").jsonPrimitive.content, result.vttFile!!.readText())
            val chaptersJson = expected.getValue("chapters_json").jsonPrimitive.content
            assertTrue(chaptersJson.contains("\"episode.mp3\""))
            assertEquals(chaptersJson.replace("\"episode.mp3\"", "\"episode.wav\""), result.chaptersFile!!.readText())

            assertEquals("speech RMS", expected.getValue("rms").jsonPrimitive.double, stats.rms, 0.0)
            assertEquals("speech gain", expected.getValue("gain").jsonPrimitive.double, stats.gain, 0.0)

            val length = expected.getValue("length").jsonPrimitive.long
            val wav = result.audioFile.readBytes()
            assertEquals(44 + 2 * length, wav.size.toLong())
            assertEquals(wav.size.toLong(), result.sizeBytes)
            assertEquals(wav.copyOfRange(0, 44).toList(), wavHeader(length, 24000).toList())
            val pcm = ByteBuffer.wrap(wav, 44, wav.size - 44).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                .let { buffer -> ShortArray(buffer.remaining()).also { buffer.get(it) } }
            comparePcm(name, expected, pcm, wav)

            assertEquals(setOf("episode.wav", "episode.vtt", "episode.chapters.json"),
                outDir.listFiles().orEmpty().map(File::getName).toSet())
        } finally {
            outDir.deleteRecursively()
        }
    }

    /** The 16-bit mix: identical bytes, else the first 0.1 s block that differs. */
    private fun comparePcm(name: String, expected: JsonObject, pcm: ShortArray, wav: ByteArray) {
        if (AudioParityTest.sha256(wav.copyOfRange(44, wav.size)) == expected.getValue("pcm_sha256").jsonPrimitive.content) {
            return
        }
        val sums = expected.getValue("block_sums").jsonArray.map { it.jsonPrimitive.long }
        val absSums = expected.getValue("block_abs_sums").jsonArray.map { it.jsonPrimitive.long }
        val differing = ArrayList<String>()
        for (b in sums.indices) {
            val block = pcm.copyOfRange(b * 2400, minOf(pcm.size, (b + 1) * 2400))
            val sum = block.sumOf { it.toLong() }
            val absSum = block.sumOf { Math.abs(it.toInt()).toLong() }
            if (sum != sums[b] || absSum != absSums[b]) {
                differing.add("block $b (${b * 0.1} s): sum ${sums[b]} vs $sum, |sum| ${absSums[b]} vs $absSum")
            }
        }
        fail("$name: the 16-bit mix differs from Python's in ${differing.size} of ${sums.size} blocks:\n" +
            differing.take(10).joinToString("\n"))
    }

    companion object {
        val CHECKED = setOf("test_audio", "test_audio_speed_1_1", "short", "odd", "golden_pf_loan_vs_invest",
            "golden_small_smoke")

        fun specOf(o: JsonObject): EpisodeSpec {
            fun JsonObject.str(key: String) = getValue(key).jsonPrimitive.content
            fun JsonObject.strings(key: String): Map<String, String> =
                this[key]?.jsonObject?.mapValues { it.value.jsonPrimitive.content } ?: emptyMap()
            val chapters = o.getValue("chapters").jsonArray.map { c ->
                val chapter = c.jsonObject
                SpokenChapter(chapter.str("id"), chapter.str("title"), chapter.getValue("segments").jsonArray.map { g ->
                    val segment = g.jsonObject
                    SpokenSegment(segment.str("id"), segment.str("speaker"), segment.getValue("sentences").jsonArray.map { s ->
                        val sentence = s.jsonObject
                        SpokenSentence(sentence.str("id"), sentence.str("text"), sentence.str("speak"))
                    })
                })
            }
            return EpisodeSpec(
                title = o.str("title"),
                description = o.str("description"),
                chapters = chapters,
                voices = o.strings("voices"),
                speed = o["speed"]?.jsonPrimitive?.double ?: 1.0,
                chime = o["chime"]?.jsonPrimitive?.boolean ?: true,
                comment = o["comment"]?.jsonPrimitive?.content,
                lexicon = o.strings("lexicon"),
                artist = o["artist"]?.jsonPrimitive?.content ?: "Forum Listener",
                album = o["album"]?.jsonPrimitive?.content ?: "Forum Listener",
            )
        }
    }
}
