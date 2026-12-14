package app.forumlistener.digest.audio

import app.forumlistener.digest.cpLen
import app.forumlistener.digest.pyRStrip
import app.forumlistener.digest.pyRoundInt
import app.forumlistener.digest.speech.pyLower
import java.util.zip.CRC32
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * A port of listener/tts/tone.py: a deterministic stand-in for speech, one harmonic tone burst per word,
 * 150 words per minute at speed 1.0. Computed in double precision in the order numpy uses, so that it
 * gives the same samples as the Python engine (up to the last bit of the math library).
 */
class ToneSynthesizer(override val sampleRate: Int = 24000) : SpeechSynthesizer {
    override val name: String = "tone"

    override fun voices(): List<String> = VOICES.keys.sorted()

    override fun defaultVoices(): Map<String, String> = DEFAULT_VOICES

    override fun synthesize(text: String, voice: String, speed: Double): FloatArray {
        val checkedVoice = checkVoice(this, voice)
        val checkedSpeed = checkSpeed(speed)
        val words = WORD_RE.findAll(text).map { it.value }.toList()
        if (words.isEmpty()) return FloatArray(0)
        val sr = sampleRate
        val slot = pyRoundInt(sr * 60.0 / (WORDS_PER_MINUTE * checkedSpeed)).toInt()
        val out = FloatArray(slot * words.size)
        val base = VOICES.getValue(checkedVoice)
        val question = pyRStrip(text).endsWith("?")
        val nyquist = 0.45 * sr
        for ((i, word) in words.withIndex()) {
            val crc = CRC32().apply { update(pyLower(word).toByteArray(Charsets.UTF_8)) }.value
            val h = crc.toDouble() / 4294967295.0  // stable across runs
            val burst = (slot * minOf(0.85, 0.5 + 0.04 * cpLen(word))).toInt()
            val t = DoubleArray(burst) { it.toDouble() / sr }
            val span = burst.toDouble() / sr
            val frac = DoubleArray(burst) { t[it] / span }
            // Pitch: per-word variation, a gentle fall across the sentence, a final fall (or rise for a
            // question), and a little vibrato.
            val f0Base = base * (0.94 + 0.12 * h) * (1.0 - 0.08 * i / maxOf(1, words.size - 1))
            val f0 = DoubleArray(burst) { k ->
                var f = f0Base
                if (i == words.size - 1) f *= (1.0 + (if (question) 0.18 else -0.12) * frac[k])
                f * (1.0 + 0.012 * sin(2 * PI * 5.0 * t[k]))
            }
            val phase = DoubleArray(burst)
            var sum = 0.0
            for (k in 0 until burst) {
                sum += f0[k]
                phase[k] = 2 * PI * sum / sr
            }
            var maxF0 = Double.NEGATIVE_INFINITY
            for (f in f0) if (f > maxF0) maxF0 = f
            val wave = DoubleArray(burst)
            for ((k, amp) in PARTIALS) {
                if (maxF0 * k < nyquist) {
                    for (j in 0 until burst) wave[j] += amp * sin(k * phase[j])
                }
            }
            val syllables = maxOf(1L, pyRoundInt(cpLen(word) / 3.0)).toInt()
            val env = DoubleArray(burst) { k ->
                val s = sin(PI * syllables * frac[k])
                0.55 + 0.45 * (s * s)
            }
            val attack = (0.012 * sr).toInt()
            val release = (0.03 * sr).toInt()
            for (k in 0 until minOf(attack, burst)) env[k] *= 0.5 - 0.5 * cos(PI * k / maxOf(1, attack))
            for (k in 0 until minOf(release, burst)) {
                env[burst - release + k] *= 0.5 + 0.5 * cos(PI * k / maxOf(1, release))
            }
            for (k in 0 until burst) out[i * slot + k] = (0.3 * env[k] * wave[k]).toFloat()
        }
        for (k in out.indices) out[k] = out[k].coerceIn(-1f, 1f)
        return out
    }

    companion object {
        const val WORDS_PER_MINUTE = 150.0
        val VOICES: Map<String, Double> = mapOf("tone-low" to 110.0, "tone-mid" to 165.0, "tone-high" to 220.0)
        val DEFAULT_VOICES: Map<String, String> = mapOf("narrator" to "tone-mid", "host_a" to "tone-high", "host_b" to "tone-low")
        private val WORD_RE = Regex("[\\p{L}\\p{N}]+(?:['’][\\p{L}\\p{N}]+)*")
        private val PARTIALS = listOf(1.0 to 1.0, 2.0 to 0.5, 3.0 to 0.28, 4.0 to 0.12, 5.0 to 0.06)
    }
}
