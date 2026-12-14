package app.forumlistener.local

import android.content.Context
import android.os.Bundle
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import app.forumlistener.data.api.VoiceChoice
import app.forumlistener.digest.audio.SpeechSynthesizer
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A speech problem, with a message for the user. */
class SpeechException(message: String) : RuntimeException(message)

/** The voices the Settings screen offers, and a way to try one. */
interface LocalSpeech {
    fun voiceChoices(): List<VoiceChoice>
    fun voiceNames(): Set<String> = voiceChoices().mapTo(LinkedHashSet()) { it.name }
    fun defaultVoice(): String?
    /** Another voice for the second host, unlike [first] where the phone has one. */
    fun secondVoice(first: String): String?
    fun label(name: String): String
    fun previewWav(voice: String, speed: Double): ByteArray
}

/** The phone's voices: what the Settings screen shows and what records episodes (tests use a fake). */
interface PhoneVoices : SpeechSynthesizer, LocalSpeech

/**
 * Episodes read by the phone's own text-to-speech engine (usually Speech Services by Google),
 * with the voices installed on the phone. Each piece of text is synthesized to a WAV file and
 * read back as samples, so the episode can be assembled with chapters and a transcript exactly
 * as on the server. Calls block; never make them on the main thread.
 */
class AndroidSpeech(context: Context) : PhoneVoices {
    private val appContext = context.applicationContext
    private val dir = File(appContext.cacheDir, "tts")
    private val lock = Any()
    private var tts: TextToSpeech? = null
    private var english: List<Voice> = emptyList()
    private val pending = ConcurrentHashMap<String, Pending>()
    private var counter = 0L
    @Volatile private var rate = 0

    private class Pending {
        val latch = CountDownLatch(1)
        @Volatile var error: Int? = null
    }

    override val name: String = "android"

    /** The engine's output rate (found by reading a short test phrase); every voice is resampled to it. */
    override val sampleRate: Int
        get() {
            if (rate == 0) synchronized(lock) {
                if (rate == 0) rate = runCatching { readWav(synthesizeFile("Hello.", null, 1.0)).first }.getOrDefault(DEFAULT_RATE)
            }
            return rate
        }

    // --------------------------------------------------------------------- voices
    override fun voices(): List<String> = englishVoices().map { it.name }

    override fun defaultVoices(): Map<String, String> {
        val first = defaultVoice() ?: return emptyMap()
        return mapOf("narrator" to first, "host_a" to first, "host_b" to (secondVoice(first) ?: first))
    }

    override fun voiceChoices(): List<VoiceChoice> = runCatching { englishVoices() }.getOrDefault(emptyList())
        .map { VoiceChoice(it.name, label(it)) }

    override fun defaultVoice(): String? = runCatching {
        val voices = englishVoices()
        val engineDefault = engine().defaultVoice
        (voices.firstOrNull { it.name == engineDefault?.name } ?: voices.firstOrNull())?.name
    }.getOrNull()

    override fun secondVoice(first: String): String? = runCatching {
        val voices = englishVoices()
        val a = voices.firstOrNull { it.name == first } ?: return@runCatching voices.firstOrNull()?.name
        (voices.firstOrNull { it.name != first && it.locale == a.locale } ?: voices.firstOrNull { it.name != first } ?: a).name
    }.getOrNull()

    override fun label(name: String): String = runCatching { englishVoices().firstOrNull { it.name == name }?.let(::label) }.getOrNull() ?: name

    private fun label(voice: Voice): String {
        val voices = englishVoices().filter { it.locale == voice.locale }
        val country = voice.locale.getDisplayCountry(Locale.ENGLISH).ifEmpty { voice.locale.getDisplayLanguage(Locale.ENGLISH) }
        val number = voices.indexOfFirst { it.name == voice.name } + 1
        return if (voices.size > 1) "$country English, voice $number" else "$country English"
    }

    /** English voices that work offline, United States first, then the best quality. */
    private fun englishVoices(): List<Voice> = synchronized(lock) {
        engine()
        english
    }

    // ------------------------------------------------------------------- speaking
    override fun synthesize(text: String, voice: String, speed: Double): FloatArray {
        if (text.isBlank()) return FloatArray(0)
        val file = synthesizeFile(text, voice, speed)
        try {
            val (fileRate, samples) = readWav(file)
            return resample(samples, fileRate, sampleRate)
        } finally {
            file.delete()
        }
    }

    override fun previewWav(voice: String, speed: Double): ByteArray {
        val file = synthesizeFile(PREVIEW_TEXT, voice.ifEmpty { null }, speed)
        try {
            return file.readBytes()
        } finally {
            file.delete()
        }
    }

    private fun synthesizeFile(text: String, voice: String?, speed: Double): File = synchronized(lock) {
        val engine = engine()
        val chosen = voice?.let { v -> english.firstOrNull { it.name == v } } ?: english.firstOrNull { it.name == engine.defaultVoice?.name } ?: english.firstOrNull()
        if (chosen != null) engine.voice = chosen else engine.language = Locale.US
        engine.setSpeechRate(speed.toFloat().coerceIn(0.5f, 2f))
        engine.setPitch(1f)
        dir.mkdirs()
        counter += 1
        val id = "piece-$counter"
        val file = File(dir, "$id.wav")
        val waiting = Pending()
        pending[id] = waiting
        try {
            val params = Bundle().apply { putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, id) }
            if (engine.synthesizeToFile(text.take(MAX_INPUT), params, file, id) != TextToSpeech.SUCCESS) {
                throw SpeechException("This phone's text-to-speech couldn't read a sentence.")
            }
            if (!waiting.latch.await(PIECE_TIMEOUT_S, TimeUnit.SECONDS)) {
                engine.stop()
                throw SpeechException("This phone's text-to-speech stopped answering.")
            }
            waiting.error?.let { code -> throw SpeechException("This phone's text-to-speech failed (error $code). Check that its voices are downloaded in Android's settings.") }
            if (!file.isFile || file.length() <= 44) throw SpeechException("This phone's text-to-speech made no audio.")
            return file
        } catch (e: InterruptedException) {
            engine.stop()
            Thread.currentThread().interrupt()
            throw SpeechException("Stopped.")
        } finally {
            pending.remove(id)
        }
    }

    /** Starts the phone's speech engine once (it answers on the main thread, so never wait for it there). */
    private fun engine(): TextToSpeech {
        tts?.let { return it }
        check(Looper.myLooper() != Looper.getMainLooper()) { "Speech must not start on the main thread." }
        val ready = CountDownLatch(1)
        var status = TextToSpeech.ERROR
        val engine = TextToSpeech(appContext) { s ->
            status = s
            ready.countDown()
        }
        if (!ready.await(INIT_TIMEOUT_S, TimeUnit.SECONDS) || status != TextToSpeech.SUCCESS) {
            engine.shutdown()
            throw SpeechException(
                "This phone's text-to-speech isn't working. In Android's settings, under Text-to-speech output, choose an " +
                    "engine (such as Speech Services by Google) and download an English voice.",
            )
        }
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}

            override fun onDone(utteranceId: String?) {
                pending[utteranceId]?.latch?.countDown()
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                pending[utteranceId]?.let {
                    it.error = TextToSpeech.ERROR
                    it.latch.countDown()
                }
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                pending[utteranceId]?.let {
                    it.error = errorCode
                    it.latch.countDown()
                }
            }
        })
        english = runCatching { engine.voices.orEmpty() }.getOrDefault(emptySet())
            .filter { v ->
                v.locale.language == "en" && !v.isNetworkConnectionRequired &&
                    TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in v.features.orEmpty()
            }
            .sortedWith(
                compareBy<Voice> { if (it.locale.country == "US") 0 else 1 }
                    .thenBy { it.locale.toString() }
                    .thenByDescending { it.quality }
                    .thenBy { it.name },
            )
        tts = engine
        return engine
    }

    fun shutdown() = synchronized(lock) {
        tts?.shutdown()
        tts = null
    }

    companion object {
        const val PREVIEW_TEXT = "Here's what the thread said, who said it, and where people disagreed."
        private const val DEFAULT_RATE = 24_000
        private const val MAX_INPUT = 3900
        private const val INIT_TIMEOUT_S = 20L
        private const val PIECE_TIMEOUT_S = 120L

        /** (sample rate, mono samples in -1..1) of a 16-bit PCM WAV file, as text-to-speech engines write them. */
        internal fun readWav(file: File): Pair<Int, FloatArray> = readWav(file.readBytes())

        internal fun readWav(bytes: ByteArray): Pair<Int, FloatArray> {
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            if (bytes.size < 12 || String(bytes, 0, 4, Charsets.US_ASCII) != "RIFF" || String(bytes, 8, 4, Charsets.US_ASCII) != "WAVE") {
                throw SpeechException("This phone's text-to-speech wrote audio this app can't read.")
            }
            var pos = 12
            var rate = 0
            var channels = 1
            var bits = 16
            while (pos + 8 <= bytes.size) {
                val id = String(bytes, pos, 4, Charsets.US_ASCII)
                val size = buf.getInt(pos + 4).toLong() and 0xffffffffL
                val body = pos + 8
                if (id == "fmt ") {
                    channels = buf.getShort(body + 2).toInt()
                    rate = buf.getInt(body + 4)
                    bits = buf.getShort(body + 14).toInt()
                } else if (id == "data") {
                    if (bits != 16 || rate <= 0) throw SpeechException("This phone's text-to-speech wrote audio this app can't read ($bits-bit).")
                    // Some engines leave the size at 0 (or too big) because they write the file as they go.
                    val end = if (size == 0L || body + size > bytes.size) bytes.size else (body + size).toInt()
                    val frames = (end - body) / (2 * channels)
                    val out = FloatArray(frames)
                    for (i in 0 until frames) {
                        var sum = 0
                        for (c in 0 until channels) sum += buf.getShort(body + (i * channels + c) * 2).toInt()
                        out[i] = sum / channels / 32768f
                    }
                    return rate to out
                }
                pos = body + size.toInt() + (size.toInt() and 1)
            }
            throw SpeechException("This phone's text-to-speech wrote no audio.")
        }

        /** Linear resampling (speech only; good enough for voices that differ from the engine's usual rate). */
        internal fun resample(samples: FloatArray, from: Int, to: Int): FloatArray {
            if (from == to || samples.isEmpty()) return samples
            val n = ((samples.size.toLong() * to + from / 2) / from).toInt().coerceAtLeast(1)
            val out = FloatArray(n)
            val step = from.toDouble() / to
            for (i in 0 until n) {
                val x = i * step
                val j = x.toInt().coerceAtMost(samples.size - 1)
                val k = (j + 1).coerceAtMost(samples.size - 1)
                val f = (x - j).toFloat()
                out[i] = samples[j] * (1 - f) + samples[k] * f
            }
            return out
        }
    }
}
