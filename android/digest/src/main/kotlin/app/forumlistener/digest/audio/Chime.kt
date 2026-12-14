package app.forumlistener.digest.audio

import app.forumlistener.digest.pyRoundInt
import app.forumlistener.digest.speech.pyStrRepr
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

// Short generated chimes for the start, chapter breaks and end of an episode (listener/audio/chime.py).
// Bell-like notes (a few sine partials with exponential decay) on a C major chord: a rising arpeggio for
// the intro, a soft two-note figure between chapters and a falling one for the outro. Computed in double
// precision in the same order as the numpy code, then rounded to float.

val CHIME_KINDS: List<String> = listOf("intro", "chapter", "outro")
const val CHIME_PEAK_DBFS = -18.0
const val CHIME_MAX_SECONDS = 1.2

private class Note(val onset: Double, val freq: Double, val level: Double)
private class Partial(val multiple: Double, val amp: Double, val tau: Double)

private val NOTES: Map<String, List<Note>> = mapOf(
    "intro" to listOf(Note(0.00, 523.25, 0.85), Note(0.12, 659.25, 0.85), Note(0.24, 783.99, 1.0)),  // C5 E5 G5
    "chapter" to listOf(Note(0.00, 783.99, 0.8), Note(0.14, 1046.50, 1.0)),                         // G5 C6
    "outro" to listOf(Note(0.00, 783.99, 1.0), Note(0.13, 659.25, 0.9), Note(0.26, 523.25, 0.9)),   // G5 E5 C5
)
private val LENGTHS: Map<String, Double> = mapOf("intro" to 1.1, "chapter" to 0.9, "outro" to 1.2)

// (frequency multiple, amplitude, decay time constant in seconds): the slightly inharmonic upper partial
// gives a bell colour and dies away first.
private val PARTIALS: List<Partial> = listOf(
    Partial(1.0, 1.0, 0.32), Partial(2.0, 0.30, 0.18), Partial(3.0, 0.10, 0.10), Partial(4.16, 0.05, 0.06),
)

/** A mono chime of at most 1.2 s with its peak at about -18 dBFS. */
fun chime(sampleRate: Int, kind: String = "intro"): FloatArray {
    val notes = NOTES[kind]
        ?: throw IllegalArgumentException("Unknown chime kind ${pyStrRepr(kind)}; choose one of ${CHIME_KINDS.joinToString(", ")}")
    val sr = sampleRate
    val n = pyRoundInt(minOf(LENGTHS.getValue(kind), CHIME_MAX_SECONDS) * sr).toInt()
    val t = DoubleArray(n) { it.toDouble() / sr }
    val out = DoubleArray(n)
    val nyquist = 0.45 * sr
    val note = DoubleArray(n)
    for (nt in notes) {
        note.fill(0.0)
        for (p in PARTIALS) {
            val f = nt.freq * p.multiple
            if (f < nyquist) {
                val omega = 2 * PI * f
                for (i in 0 until n) {
                    val tt = t[i] - nt.onset
                    val x = if (tt >= 0) tt else 0.0
                    note[i] += p.amp * sin(omega * x) * exp(-x / p.tau)
                }
            }
        }
        for (i in 0 until n) {
            val tt = t[i] - nt.onset
            if (tt >= 0) {
                val attack = 1.0 - exp(-tt / 0.004)  // 4 ms soft attack, no click
                out[i] += nt.level * attack * note[i]
            } else {
                out[i] += 0.0
            }
        }
    }
    val fade = minOf(n, (0.08 * sr).toInt())  // make sure it ends exactly at silence
    for (k in 0 until fade) out[n - fade + k] *= 0.5 + 0.5 * cos(PI * k / fade)
    var peak = 0.0
    for (v in out) peak = maxOf(peak, abs(v))
    if (peak > 0) {
        val scale = Math.pow(10.0, CHIME_PEAK_DBFS / 20) / peak
        for (i in 0 until n) out[i] *= scale
    }
    return FloatArray(n) { out[it].toFloat() }
}
