package app.forumlistener.digest.audio

import app.forumlistener.digest.Parity
import app.forumlistener.digest.speech.pyStrRepr
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Base64
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Transcript files, chimes and WAV helpers match listener/audio (fixtures: tools/parity_speech.py). */
class AudioParityTest {
    private fun fixture(name: String): JsonElement = Parity.json("speech/$name")

    private val JsonElement.str: String get() = jsonPrimitive.content
    private val JsonElement.strOrNull: String? get() = if (this is JsonNull) null else jsonPrimitive.content

    @Test
    fun vttTimestampsMatchPython() {
        for (case in fixture("transcript.json").jsonObject.getValue("vtt_timestamp").jsonArray) {
            val seconds = case.jsonArray[0].jsonPrimitive.double
            assertEquals("vtt_timestamp($seconds)", case.jsonArray[1].str, vttTimestamp(seconds))
        }
    }

    @Test
    fun vttMatchesPython() {
        for (case in fixture("transcript.json").jsonObject.getValue("vtt").jsonArray) {
            val o = case.jsonObject
            val sentences = o.getValue("sentences").jsonArray.map { sentenceTiming(it.jsonObject) }
            val tags = o.getValue("voice_tags").let { if (it is JsonNull) null else it.jsonPrimitive.boolean }
            assertEquals(o.getValue("text").str, buildVtt(sentences, tags))
        }
    }

    @Test
    fun chaptersJsonMatchesPython() {
        for (case in fixture("transcript.json").jsonObject.getValue("chapters").jsonArray) {
            val o = case.jsonObject
            val marks = o.getValue("chapters").jsonArray.map { chapterMark(it.jsonObject) }
            val doc = buildChaptersJson(marks, title = o.getValue("title").strOrNull, author = o.getValue("author").strOrNull,
                podcastName = o.getValue("podcast_name").strOrNull, fileName = o.getValue("file_name").strOrNull)
            assertEquals(o.getValue("text").str, chaptersJsonText(doc))
        }
    }

    /**
     * Chimes are computed in double precision with the JVM's sin, exp and cos, which can differ from
     * numpy's in the last bit; after rounding to float the samples are expected to be identical, and the
     * test allows a few float steps where they are not.
     */
    @Test
    fun chimesMatchPython() {
        var identical = 0
        val cases = fixture("chime.json").jsonArray
        for (case in cases) {
            val o = case.jsonObject
            val rate = o.getValue("sample_rate").jsonPrimitive.int
            val kind = o.getValue("kind").str
            val audio = chime(rate, kind)
            assertEquals("$kind at $rate Hz: length", o.getValue("length").jsonPrimitive.int, audio.size)
            if (sha256(floatBytes(audio)) == o.getValue("sha256").str) {
                identical++
                continue
            }
            val expected = floats(o.getValue("every_37th").str)
            for ((i, value) in expected.withIndex()) {
                val actual = audio[i * 37]
                assertTrue("$kind at $rate Hz, sample ${i * 37}: python $value, kotlin $actual",
                    Math.abs(actual - value) <= 4 * Math.ulp(value))
            }
        }
        println("chimes: $identical of ${cases.size} bit-identical to Python's")
    }

    @Test
    fun floatToInt16MatchesPython() {
        val doc = fixture("wav.json").jsonObject.getValue("float_to_int16").jsonObject
        val values = floats(doc.getValue("values").str)
        val ints = doc.getValue("ints").jsonArray.map { it.jsonPrimitive.int }
        assertEquals(ints, values.map { floatToInt16(it).toInt() })
        val q = fixture("wav.json").jsonObject.getValue("quantize").jsonObject
        assertFloatsEqual(floats(q.getValue("out").str), quantize(floats(q.getValue("values").str)), "quantize")
    }

    @Test
    fun wavBytesMatchPython() {
        val doc = fixture("wav.json").jsonObject.getValue("wav_bytes").jsonObject
        val expected = Base64.getDecoder().decode(doc.getValue("bytes").str)
        assertArrayEquals(expected, wavBytes(floats(doc.getValue("samples").str), doc.getValue("rate").jsonPrimitive.int))
    }

    @Test
    fun parseWavBytesMatchesPython() {
        for (case in fixture("wav.json").jsonObject.getValue("parse").jsonArray) {
            val o = case.jsonObject
            val name = o.getValue("name").str
            val data = Base64.getDecoder().decode(o.getValue("data").str)
            val error = o["error"]?.str
            if (error != null) {
                try {
                    parseWavBytes(data)
                    fail("$name: expected an error ($error)")
                } catch (e: IllegalArgumentException) {
                    assertEquals(name, error, e.message)
                }
                continue
            }
            val (samples, rate) = parseWavBytes(data)
            assertEquals(name, o.getValue("rate").jsonPrimitive.int, rate)
            assertFloatsEqual(floats(o.getValue("samples").str), samples, name)
        }
    }

    @Test
    fun resampleLinearMatchesPython() {
        for (case in fixture("wav.json").jsonObject.getValue("resample").jsonArray) {
            val o = case.jsonObject
            val rateIn = o.getValue("rate_in").jsonPrimitive.int
            val rateOut = o.getValue("rate_out").jsonPrimitive.int
            val out = resampleLinear(floats(o.getValue("samples").str), rateIn, rateOut)
            assertFloatsEqual(floats(o.getValue("out").str), out, "$rateIn -> $rateOut")
        }
    }

    @Test
    fun errorMessagesMatchPython() {
        val doc = fixture("errors.json").jsonObject
        for (case in doc.getValue("repr").jsonArray) {
            assertEquals(case.jsonArray[1].str, pyStrRepr(case.jsonArray[0].str))
        }
        val synth = ToneSynthesizer()
        for (case in doc.getValue("check_voice").jsonArray) {
            val o = case.jsonObject
            val voice = o.getValue("voice").strOrNull
            expectOutcome(o, "TTSError", "check_voice($voice)") { checkVoice(synth, voice) }
        }
        for (case in doc.getValue("check_speed").jsonArray) {
            val o = case.jsonObject
            val speed = pyFloat(o.getValue("speed").str)
            expectOutcome(o, "TTSError", "check_speed($speed)") { pyStrFloat(checkSpeed(speed)) }
        }
        for (case in doc.getValue("basename").jsonArray) {
            val o = case.jsonObject
            val basename = o.getValue("basename").str
            val outDir = Files.createTempDirectory("basename").toFile()
            try {
                // The basename is checked before anything is synthesized or written.
                expectOutcome(o, "ValueError", "basename ${pyStrRepr(basename)}") {
                    renderEpisode(EpisodeSpec("t", "", emptyList()), outDir, synth, basename)
                    basename
                }
            } catch (e: IllegalArgumentException) {
                // A valid basename gets as far as the empty episode.
                assertEquals("The episode has nothing to say: no sentence has speakable text", e.message)
                assertEquals(basename, o["value"]?.str)
            } finally {
                outDir.deleteRecursively()
            }
        }
        for (case in doc.getValue("chime").jsonArray) {
            val (kind, message) = case.jsonArray.map { it.str }
            val e = assertThrows(IllegalArgumentException::class.java) { chime(24000, kind) }
            assertEquals(message, e.message)
        }
    }

    private fun expectOutcome(o: JsonObject, pythonError: String, what: String, block: () -> String) {
        val message = o["message"]?.str
        if (message == null) {
            assertEquals(what, o.getValue("value").str, block())
            return
        }
        assertEquals(what, pythonError, o.getValue("error").str)
        val thrown = try {
            block()
            null
        } catch (e: TtsException) {
            if (pythonError != "TTSError") throw e
            e
        } catch (e: IllegalArgumentException) {
            if (pythonError != "ValueError" || e.message == "The episode has nothing to say: no sentence has speakable text") throw e
            e
        }
        assertEquals(what, message, thrown?.message)
    }

    private fun pyFloat(repr: String): Double = when (repr) {
        "nan" -> Double.NaN
        "inf" -> Double.POSITIVE_INFINITY
        "-inf" -> Double.NEGATIVE_INFINITY
        else -> repr.toDouble()
    }

    private fun pyStrFloat(value: Double): String = app.forumlistener.digest.pyFloatRepr(value)

    companion object {
        fun sentenceTiming(o: JsonObject) = SentenceTiming(
            o.getValue("id").jsonPrimitive.content, o.getValue("chapter_id").jsonPrimitive.content,
            o.getValue("segment_id").jsonPrimitive.content, o.getValue("speaker").jsonPrimitive.content,
            o.getValue("start").jsonPrimitive.double, o.getValue("end").jsonPrimitive.double,
            o.getValue("text").jsonPrimitive.content,
        )

        fun chapterMark(o: JsonObject) = ChapterMark(
            o.getValue("id").jsonPrimitive.content, o.getValue("title").jsonPrimitive.content,
            o.getValue("start").jsonPrimitive.double, o.getValue("end").jsonPrimitive.double,
        )

        fun floats(base64: String): FloatArray {
            val buffer = ByteBuffer.wrap(Base64.getDecoder().decode(base64)).order(ByteOrder.LITTLE_ENDIAN)
            return FloatArray(buffer.remaining() / 4) { buffer.getFloat() }
        }

        fun floatBytes(values: FloatArray): ByteArray =
            ByteBuffer.allocate(4 * values.size).order(ByteOrder.LITTLE_ENDIAN).apply { values.forEach(::putFloat) }.array()

        fun sha256(data: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it.toInt() and 0xff) }

        fun assertFloatsEqual(expected: FloatArray, actual: FloatArray, what: String) {
            assertEquals("$what: length", expected.size, actual.size)
            for (i in expected.indices) {
                val same = expected[i] == actual[i] || (expected[i].isNaN() && actual[i].isNaN())
                if (!same) fail("$what: sample $i: python ${expected[i]}, kotlin ${actual[i]}")
            }
        }
    }
}
