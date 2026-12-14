package app.forumlistener.digest.audio

import app.forumlistener.digest.DigestJson
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** What renderEpisode() promises the app, beyond parity with Python: files, errors, cancellation, levels. */
class RenderBehaviorTest {
    private val outDir: File = Files.createTempDirectory("render").toFile()

    @After
    fun cleanUp() {
        outDir.deleteRecursively()
    }

    private fun spec(vararg sentences: String, speed: Double = 1.0, voices: Map<String, String> = emptyMap()) = EpisodeSpec(
        title = "Title", description = "Description", speed = speed, voices = voices,
        chapters = listOf(
            SpokenChapter("c1", "One", listOf(SpokenSegment("g1", "narrator",
                sentences.mapIndexed { i, text -> SpokenSentence("s$i", text, text) }))),
            SpokenChapter("c2", "Two", listOf(SpokenSegment("g2", "host_a", listOf(SpokenSentence("t", "The end.", ""))))),
        ),
    )

    /** Counts calls; [samples] replaces the tone engine's output when given. */
    private class CountingSynth(val samples: ((String) -> FloatArray)? = null) : SpeechSynthesizer {
        private val tone = ToneSynthesizer(16000)
        var calls = 0
        override val name = "counting"
        override val sampleRate = 16000
        override fun voices() = tone.voices()
        override fun defaultVoices() = tone.defaultVoices()
        override fun synthesize(text: String, voice: String, speed: Double): FloatArray {
            calls++
            return samples?.invoke(text) ?: tone.synthesize(text, voice, speed)
        }
    }

    private fun files() = outDir.listFiles().orEmpty().map(File::getName).toSet()

    @Test
    fun writesAWavAndTheTranscriptFiles() {
        val synth = CountingSynth()
        val result = renderEpisode(spec("Hello there.", "How are you?"), outDir, synth, basename = "show-1")
        assertEquals(setOf("show-1.wav", "show-1.vtt", "show-1.chapters.json"), files())
        assertEquals(File(outDir, "show-1.wav"), result.audioFile)
        assertEquals(File(outDir, "show-1.vtt"), result.vttFile)
        assertEquals(File(outDir, "show-1.chapters.json"), result.chaptersFile)
        assertEquals("audio/wav", result.mime)
        assertNull(result.loudnessLufs)
        assertEquals("counting", result.engine)
        assertEquals(mapOf("narrator" to "tone-mid", "host_a" to "tone-high"), result.voices)
        assertEquals(0, result.cacheHits)
        assertEquals(3, result.cacheMisses)
        assertEquals(3, synth.calls)
        assertEquals(result.audioFile.length(), result.sizeBytes)

        val (samples, rate) = readWav(result.audioFile)
        assertEquals(16000, rate)
        assertEquals(result.durationS * 16000, samples.size.toDouble(), 1e-6)
        assertTrue(result.chaptersFile!!.readText().contains("\"fileName\": \"show-1.wav\""))
        assertEquals(listOf("c1", "c2"), result.chapters.map { it.id })
        assertEquals(0.0, result.chapters.first().start, 0.0)
        assertEquals(result.durationS, result.chapters.last().end, 0.0)
    }

    @Test
    fun peaksAreLimitedSoNothingClips() {
        // Quiet speech with full-scale clicks (and garbage values, which become silence): bringing the speech
        // to -20 dBFS would clip the clicks, so the gain is lowered until they peak at 0.97.
        val synth = CountingSynth {
            FloatArray(4000) { i ->
                when (i) {
                    7 -> Float.NaN
                    8 -> Float.POSITIVE_INFINITY
                    9 -> Float.NEGATIVE_INFINITY
                    2000 -> 1f
                    2001 -> -1f
                    else -> (0.01 * Math.sin(i * 0.1)).toFloat()
                }
            }
        }
        val (result, stats) = renderEpisodeWithStats(spec("Clicks.", "More clicks."), outDir, synth, "episode",
            { _, _, _ -> }, { false })
        assertEquals(0.97 / stats.peak, stats.gain, 0.0)
        assertTrue(stats.gain < 0.1 / stats.rms)
        val (samples, _) = readWav(result.audioFile)
        val peak = samples.maxOf { Math.abs(it) }
        assertTrue("peak $peak", peak <= 0.97f && peak > 0.969f)
    }

    @Test
    fun quietSpeechIsBroughtToTheSpeechLevel() {
        val synth = CountingSynth { FloatArray(8000) { i -> 0.01f * Math.sin(i * 0.05).toFloat() } }
        val (_, stats) = renderEpisodeWithStats(spec("Quiet.", "Also quiet."), outDir, synth, "episode", { _, _, _ -> }, { false })
        assertEquals(0.1 / stats.rms, stats.gain, 1e-12)
        assertTrue(stats.gain > 10)
    }

    @Test
    fun progressIsReportedForEverySentence() {
        val calls = ArrayList<Triple<Int, Int, String>>()
        renderEpisode(spec("One.", "Two.", "😂"), outDir, CountingSynth(), progress = { d, t, m -> calls.add(Triple(d, t, m)) })
        assertEquals(listOf(1, 2, 3, 4, 4), calls.map { it.first })
        assertTrue(calls.all { it.second == 4 })
        assertEquals("Voicing sentence 1 of 4: One.", calls[0].third)
        assertEquals("Voicing sentence 3 of 4: 😂", calls[2].third)  // nothing to say: the text is shown
        assertEquals("Writing the WAV file", calls.last().third)
    }

    @Test
    fun anEpisodeWithNothingToSayIsRefused() {
        val e = assertThrows(IllegalArgumentException::class.java) {
            renderEpisode(EpisodeSpec("t", "d", listOf(SpokenChapter("c", "C", listOf(
                SpokenSegment("g", "narrator", listOf(SpokenSentence("s", "😂👍", "  "))))))), outDir, CountingSynth())
        }
        assertEquals("The episode has nothing to say: no sentence has speakable text", e.message)
        assertEquals(emptySet<String>(), files())
    }

    @Test
    fun badVoicesAndSpeedsAreRefusedBeforeSynthesis() {
        val synth = CountingSynth()
        val voice = assertThrows(TtsException::class.java) {
            renderEpisode(spec("Hello.", voices = mapOf("host_a" to "nope")), outDir, synth)
        }
        assertEquals("Unknown counting voice 'nope'. Available voices: tone-high, tone-low, tone-mid", voice.message)
        val speed = assertThrows(TtsException::class.java) { renderEpisode(spec("Hello.", speed = 2.5), outDir, synth) }
        assertEquals("Speed must be between 0.5 and 2.0, got 2.5", speed.message)
        assertThrows(IllegalArgumentException::class.java) { renderEpisode(spec("Hello."), outDir, synth, basename = "../x") }
        assertEquals(0, synth.calls)
        assertEquals(emptySet<String>(), files())
    }

    @Test
    fun cancellingStopsBetweenSentencesAndLeavesNothingBehind() {
        val synth = CountingSynth()
        var checks = 0
        val e = assertThrows(RenderCancelledException::class.java) {
            renderEpisode(spec("One.", "Two.", "Three.", "Four."), outDir, synth, cancelled = { ++checks > 2 })
        }
        assertTrue(e is CancellationException)
        assertEquals(2, synth.calls)
        assertEquals(emptySet<String>(), files())
    }

    @Test
    fun cancellingBeforeTheWavIsWrittenLeavesNothingBehind() {
        val synth = CountingSynth()
        var checks = 0
        assertThrows(RenderCancelledException::class.java) {
            renderEpisode(spec("One.", "Two."), outDir, synth, cancelled = { ++checks > 3 })  // 3 sentences, then the write
        }
        assertEquals(3, synth.calls)
        assertEquals(emptySet<String>(), files())
    }

    @Test
    fun aSecondRenderReplacesTheFirst() {
        renderEpisode(spec("A much longer first version of the episode."), outDir, CountingSynth())
        val second = renderEpisode(spec("Short."), outDir, CountingSynth())
        assertEquals(setOf("episode.wav", "episode.vtt", "episode.chapters.json"), files())
        assertEquals(second.sizeBytes, File(outDir, "episode.wav").length())
        assertFalse(File(outDir, "episode.vtt").readText().contains("longer"))
    }

    @Test
    fun timingsJsonUsesPythonsNames() {
        val result = renderEpisode(spec("Hello."), outDir, CountingSynth())
        val json = timingsJson(result)
        assertEquals(listOf("chapters", "sentences"), json.keys.toList())
        assertEquals(listOf("id", "title", "start", "end"), json.getValue("chapters").jsonArray[0].jsonObject.keys.toList())
        assertEquals(listOf("id", "chapter_id", "segment_id", "speaker", "start", "end", "text"),
            json.getValue("sentences").jsonArray[0].jsonObject.keys.toList())

        val timing = result.sentences[0]
        for (format in listOf(Json, DigestJson)) {
            val encoded = format.encodeToString(SentenceTiming.serializer(), timing)
            assertEquals(json.getValue("sentences").jsonArray[0], format.parseToJsonElement(encoded))
            assertEquals(timing, format.decodeFromString(SentenceTiming.serializer(), encoded))
            val mark = format.encodeToString(ChapterMark.serializer(), result.chapters[0])
            assertEquals(json.getValue("chapters").jsonArray[0], format.parseToJsonElement(mark))
        }
    }

    @Test
    fun otherSampleRatesAreKept() {
        val result = renderEpisode(spec("Hello."), outDir, ToneSynthesizer(22050))
        assertEquals(22050, readWav(result.audioFile).second)
        assertEquals(22050.0 * result.durationS, (result.audioFile.length() - 44) / 2.0, 1e-6)
    }
}
