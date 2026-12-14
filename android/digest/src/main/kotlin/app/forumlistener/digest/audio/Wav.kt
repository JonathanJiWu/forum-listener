package app.forumlistener.digest.audio

import app.forumlistener.digest.pyRoundInt
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption

// Small WAV helpers (listener/audio/wav.py): tolerant parsing, 16-bit writing and float/int conversion.
// parseWavBytes() accepts streamed WAV output (a header with a bogus or maximal size), 8/16/24/32-bit PCM,
// 32/64-bit float and WAVE_FORMAT_EXTENSIBLE, and downmixes to mono.

private const val PCM = 1
private const val FLOAT = 3
private const val EXTENSIBLE = 0xFFFE

/** Decodes a WAV file in memory into (mono samples, sample rate). Throws IllegalArgumentException. */
fun parseWavBytes(data: ByteArray): Pair<FloatArray, Int> {
    if (data.size < 12 || !data.ascii(0, "RIFF") || !data.ascii(8, "WAVE")) {
        throw IllegalArgumentException("not a RIFF/WAVE file")
    }
    val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    var pos = 12L
    var fmt: IntArray? = null  // format, channels, rate, bits
    var payloadStart = -1
    var payloadEnd = -1
    while (pos + 8 <= data.size) {
        val p = pos.toInt()
        val size = buf.getInt(p + 4).toLong() and 0xFFFFFFFFL
        val body = pos + 8
        if (data.ascii(p, "fmt ")) {
            if (size < 16 || body + 16 > data.size) throw IllegalArgumentException("truncated fmt chunk")
            val b = body.toInt()
            var audioFormat = buf.getShort(b).toInt() and 0xFFFF
            val channels = buf.getShort(b + 2).toInt() and 0xFFFF
            val rate = buf.getInt(b + 4).toLong() and 0xFFFFFFFFL
            val bits = buf.getShort(b + 14).toInt() and 0xFFFF
            if (audioFormat == EXTENSIBLE && size >= 40) audioFormat = buf.getShort(b + 24).toInt() and 0xFFFF
            fmt = intArrayOf(audioFormat, channels, rate.toInt(), bits)
        } else if (data.ascii(p, "data")) {
            // A streamed WAV has no real size in its header: take everything that follows.
            val end = if (size > 0 && size <= data.size - body) body + size else data.size.toLong()
            payloadStart = body.toInt()
            payloadEnd = end.toInt()
            break
        }
        pos = body + size + (size and 1)
    }
    val (audioFormat, channelCount, rate, bits) = fmt ?: throw IllegalArgumentException("WAV has no fmt chunk")
    if (payloadStart < 0) {
        payloadStart = 0
        payloadEnd = 0
    }
    val channels = maxOf(1, channelCount)
    val width = bits / 8
    if (width <= 0) throw IllegalArgumentException("unsupported bit depth $bits")
    val frameBytes = width * channels
    val usable = (payloadEnd - payloadStart) / frameBytes * frameBytes
    val count = usable / width
    val p0 = payloadStart
    val samples: FloatArray = when {
        audioFormat == FLOAT && bits == 32 -> FloatArray(count) { buf.getFloat(p0 + 4 * it) }
        audioFormat == FLOAT && bits == 64 -> FloatArray(count) { buf.getDouble(p0 + 8 * it).toFloat() }
        audioFormat == PCM && bits == 8 -> FloatArray(count) { ((data[p0 + it].toInt() and 0xFF).toFloat() - 128f) / 128f }
        audioFormat == PCM && bits == 16 -> FloatArray(count) { buf.getShort(p0 + 2 * it).toFloat() / 32768f }
        audioFormat == PCM && bits == 24 -> FloatArray(count) {
            val q = p0 + 3 * it
            var v = (data[q].toInt() and 0xFF) or ((data[q + 1].toInt() and 0xFF) shl 8) or
                ((data[q + 2].toInt() and 0xFF) shl 16)
            if (v >= 1 shl 23) v -= 1 shl 24
            v.toFloat() / (1 shl 23).toFloat()
        }
        audioFormat == PCM && bits == 32 -> FloatArray(count) { buf.getInt(p0 + 4 * it).toFloat() / 2147483648f }
        else -> throw IllegalArgumentException("unsupported WAV format $audioFormat with $bits bits")
    }
    val mono = if (channels > 1) {
        // numpy's mean(axis=1): a pairwise float sum of each frame, divided by the channel count.
        FloatArray(samples.size / channels) { frame -> pairwiseSum(samples, frame * channels, channels) / channels }
    } else {
        samples
    }
    for (i in mono.indices) mono[i] = mono[i].coerceIn(-1f, 1f)  // NaN stays NaN, as np.clip leaves it
    return mono to rate
}

private fun ByteArray.ascii(at: Int, text: String): Boolean =
    at + text.length <= size && text.indices.all { this[at + it] == text[it].code.toByte() }

/** numpy's pairwise_sum for float32 (blocks of 8 accumulators; 128-element leaves). */
internal fun pairwiseSum(a: FloatArray, start: Int, n: Int): Float {
    if (n < 8) {
        var res = 0f
        for (i in 0 until n) res += a[start + i]
        return res
    }
    if (n <= 128) {
        val r = FloatArray(8) { a[start + it] }
        var i = 8
        while (i < n - n % 8) {
            for (j in 0 until 8) r[j] += a[start + i + j]
            i += 8
        }
        var res = ((r[0] + r[1]) + (r[2] + r[3])) + ((r[4] + r[5]) + (r[6] + r[7]))
        while (i < n) res += a[start + i++]
        return res
    }
    var n2 = n / 2
    n2 -= n2 % 8
    return pairwiseSum(a, start, n2) + pairwiseSum(a, start + n2, n - n2)
}

/** numpy's pairwise_sum for float64. */
internal fun pairwiseSum(a: DoubleArray, start: Int, n: Int): Double {
    if (n < 8) {
        var res = 0.0
        for (i in 0 until n) res += a[start + i]
        return res
    }
    if (n <= 128) {
        val r = DoubleArray(8) { a[start + it] }
        var i = 8
        while (i < n - n % 8) {
            for (j in 0 until 8) r[j] += a[start + i + j]
            i += 8
        }
        var res = ((r[0] + r[1]) + (r[2] + r[3])) + ((r[4] + r[5]) + (r[6] + r[7]))
        while (i < n) res += a[start + i++]
        return res
    }
    var n2 = n / 2
    n2 -= n2 % 8
    return pairwiseSum(a, start, n2) + pairwiseSum(a, start + n2, n - n2)
}

fun readWav(file: File): Pair<FloatArray, Int> = parseWavBytes(file.readBytes())

/** `np.round(np.clip(x, -1, 1) * 32767.0)` in float precision (ties to even), as a 16-bit sample. */
fun floatToInt16(sample: Float): Short = Math.rint((sample.coerceIn(-1f, 1f) * 32767f).toDouble()).toInt().toShort()

fun floatToInt16(samples: FloatArray): ShortArray = ShortArray(samples.size) { floatToInt16(samples[it]) }

fun int16ToFloat(samples: ShortArray): FloatArray = FloatArray(samples.size) { samples[it] / 32768f }

/** Rounds float samples to what a 16-bit WAV stores, so all audio is treated as if read from one. */
fun quantize(samples: FloatArray): FloatArray = FloatArray(samples.size) { floatToInt16(samples[it]) / 32768f }

/** The 44-byte header of a mono 16-bit PCM WAV holding [frames] samples, as Python's wave module writes it. */
fun wavHeader(frames: Long, sampleRate: Int): ByteArray {
    val dataBytes = frames * 2
    require(dataBytes + 36 <= 0xFFFFFFFFL) { "too long for a WAV file" }
    return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray(Charsets.US_ASCII))
        putInt((36 + dataBytes).toInt())
        put("WAVE".toByteArray(Charsets.US_ASCII))
        put("fmt ".toByteArray(Charsets.US_ASCII))
        putInt(16)
        putShort(PCM.toShort())
        putShort(1)  // channels
        putInt(sampleRate)
        putInt(sampleRate * 2)  // byte rate
        putShort(2)  // block align
        putShort(16)  // bits per sample
        put("data".toByteArray(Charsets.US_ASCII))
        putInt(dataBytes.toInt())
    }.array()
}

/** Encodes mono float samples as a 16-bit PCM WAV file. */
fun wavBytes(samples: FloatArray, sampleRate: Int): ByteArray {
    val out = ByteBuffer.allocate(44 + 2 * samples.size).order(ByteOrder.LITTLE_ENDIAN)
    out.put(wavHeader(samples.size.toLong(), sampleRate))
    for (s in samples) out.putShort(floatToInt16(s))
    return out.array()
}

/** Writes mono float samples as a 16-bit PCM WAV, atomically (temp file + rename). */
fun writeWav(file: File, samples: FloatArray, sampleRate: Int) {
    file.absoluteFile.parentFile?.mkdirs()
    atomicWrite(file) { tmp -> tmp.writeBytes(wavBytes(samples, sampleRate)) }
}

/**
 * Writes a mono 16-bit WAV of a known length by appending samples: the header is written first, and
 * [close] checks that exactly [frames] samples were written.
 */
class WavWriter(file: File, private val frames: Long, sampleRate: Int) : Closeable {
    private val channel: FileChannel = RandomAccessFile(file, "rw").apply { setLength(0) }.channel
    private val buffer: ByteBuffer = ByteBuffer.allocateDirect(1 shl 16).order(ByteOrder.LITTLE_ENDIAN)
    private var written = 0L

    init {
        buffer.put(wavHeader(frames, sampleRate))
    }

    fun write(sample: Short) {
        if (buffer.remaining() < 2) flush()
        buffer.putShort(sample)
        written++
    }

    fun writeSilence(count: Long) {
        for (i in 0 until count) write(0)
    }

    private fun flush() {
        buffer.flip()
        while (buffer.hasRemaining()) channel.write(buffer)
        buffer.clear()
    }

    override fun close() {
        try {
            flush()
            check(written == frames) { "wrote $written samples, expected $frames" }
        } finally {
            channel.close()
        }
    }
}

/** Plain linear-interpolation resampling (np.interp at the output sample times). */
fun resampleLinear(samples: FloatArray, rateIn: Int, rateOut: Int): FloatArray {
    if (rateIn == rateOut || samples.isEmpty()) return samples
    val nOut = maxOf(1L, pyRoundInt(samples.size.toDouble() * rateOut / rateIn)).toInt()
    val step = rateIn.toDouble() / rateOut
    val last = samples.size - 1
    return FloatArray(nOut) { i ->
        val x = i * step
        when {
            x <= 0.0 -> samples[0]
            x >= last -> samples[last]
            else -> {
                val j = x.toInt()
                val x0 = j.toDouble()
                if (x == x0) {
                    samples[j]
                } else {
                    val y0 = samples[j].toDouble()
                    val slope = (samples[j + 1].toDouble() - y0) / ((j + 1).toDouble() - x0)
                    (slope * (x - x0) + y0).toFloat()  // numpy: slope * (x - xp[j]) + fp[j]
                }
            }
        }
    }
}

/** Writes [file] through a temp file in the same directory and a rename, so readers never see half a file. */
internal fun atomicWrite(file: File, write: (File) -> Unit) {
    val dir = file.absoluteFile.parentFile ?: File(".")
    val tmp = File.createTempFile(".tmp-", ".part", dir)
    try {
        write(tmp)
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    } catch (e: Throwable) {
        tmp.delete()
        throw e
    }
}
