package app.forumlistener.local

import app.forumlistener.data.api.VoiceChoice
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

/** Two voices that hum instead of speaking (Robolectric has no text-to-speech engine). */
internal class FakeVoices(private val names: List<String> = listOf("en-us-x-iol-local", "en-us-x-iom-local")) : PhoneVoices {
    @Volatile var spoken = 0

    /** Called after each piece is spoken, with the count so far (to cancel a job part-way, say). */
    @Volatile var onSpeak: ((Int) -> Unit)? = null

    override val name = "android"
    override val sampleRate = 16_000

    override fun voices(): List<String> = names

    override fun defaultVoices(): Map<String, String> =
        if (names.isEmpty()) emptyMap() else mapOf("narrator" to names[0], "host_a" to names[0], "host_b" to names.last())

    /** About 60 ms per word, at a pitch that depends on the voice. */
    override fun synthesize(text: String, voice: String, speed: Double): FloatArray {
        spoken += 1
        onSpeak?.invoke(spoken)
        val words = text.split(' ').count { it.isNotBlank() }.coerceAtLeast(1)
        val n = (sampleRate * 0.06 * words / speed).toInt()
        val pitch = if (voice == names.firstOrNull()) 220.0 else 330.0
        return FloatArray(n) { (0.2 * sin(2 * PI * pitch * it / sampleRate)).toFloat() }
    }

    override fun voiceChoices(): List<VoiceChoice> = names.mapIndexed { i, n -> VoiceChoice(n, "United States English, voice ${i + 1}") }

    override fun defaultVoice(): String? = names.firstOrNull()

    override fun secondVoice(first: String): String? = names.firstOrNull { it != first } ?: names.firstOrNull()

    override fun label(name: String): String = voiceChoices().firstOrNull { it.name == name }?.label ?: name

    override fun previewWav(voice: String, speed: Double): ByteArray {
        if (names.isEmpty()) throw SpeechException("This phone has no English voice.")
        return wav(synthesize(AndroidSpeech.PREVIEW_TEXT, voice, speed), sampleRate)
    }

    companion object {
        /** A 16-bit mono WAV file. */
        fun wav(samples: FloatArray, rate: Int, dataSize: Int? = null): ByteArray {
            val data = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            samples.forEach { data.putShort((it.coerceIn(-1f, 1f) * 32767).toInt().toShort()) }
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray()); putInt(36 + samples.size * 2); put("WAVE".toByteArray())
                put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(1); putInt(rate); putInt(rate * 2); putShort(2); putShort(16)
                put("data".toByteArray()); putInt(dataSize ?: (samples.size * 2))
            }
            return ByteArrayOutputStream().apply {
                write(header.array())
                write(data.array())
            }.toByteArray()
        }
    }
}
