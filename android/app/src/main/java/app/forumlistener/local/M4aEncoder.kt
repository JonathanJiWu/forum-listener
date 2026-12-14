package app.forumlistener.local

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * Re-encodes an episode's WAV file as AAC in an MP4 container (.m4a), about a tenth of the size,
 * with the phone's own encoder. Anything unexpected (no encoder, a file that doesn't read back
 * with the right length) gives null, and the episode keeps its WAV file.
 */
internal object M4aEncoder {
    private const val TAG = "M4aEncoder"
    private const val TIMEOUT_US = 10_000L

    fun encode(wav: File, out: File, bitrate: Int = 64_000): File? = try {
        val pcm = PcmFile.open(wav)
        encode(pcm, out, bitrate)
        if (readsBack(out, pcm.durationUs)) out else null.also { out.delete() }
    } catch (e: Exception) {
        Log.w(TAG, "Kept the WAV file: ${e.javaClass.simpleName}: ${e.message}")
        out.delete()
        null
    }

    private fun encode(pcm: PcmFile, out: File, bitrate: Int) {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, pcm.rate, pcm.channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            muxer = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val info = MediaCodec.BufferInfo()
            val frameBytes = 2 * pcm.channels
            var track = -1
            var framesIn = 0L
            var inputDone = false
            var outputDone = false
            RandomAccessFile(pcm.file, "r").use { input ->
                input.seek(pcm.dataOffset)
                var remaining = pcm.dataBytes
                val chunk = ByteArray(8192)
                while (!outputDone) {
                    if (!inputDone) {
                        val index = codec.dequeueInputBuffer(TIMEOUT_US)
                        if (index >= 0) {
                            val buffer = codec.getInputBuffer(index) ?: error("no input buffer")
                            buffer.clear()
                            val want = minOf(buffer.remaining().toLong(), chunk.size.toLong(), remaining).toInt() / frameBytes * frameBytes
                            val n = if (want > 0) input.read(chunk, 0, want) else -1
                            val ptsUs = framesIn * 1_000_000L / pcm.rate
                            if (n <= 0) {
                                codec.queueInputBuffer(index, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                buffer.put(chunk, 0, n)
                                codec.queueInputBuffer(index, 0, n, ptsUs, 0)
                                framesIn += n / frameBytes
                                remaining -= n
                            }
                        }
                    }
                    when (val index = codec.dequeueOutputBuffer(info, TIMEOUT_US)) {
                        MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                        MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            check(track < 0) { "the format changed twice" }
                            track = muxer.addTrack(codec.outputFormat)
                            muxer.start()
                            muxerStarted = true
                        }
                        else -> if (index >= 0) {
                            val buffer = codec.getOutputBuffer(index) ?: error("no output buffer")
                            val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                            if (!config && info.size > 0) {
                                check(muxerStarted) { "audio came before its format" }
                                buffer.position(info.offset)
                                buffer.limit(info.offset + info.size)
                                muxer.writeSampleData(track, buffer, info)
                            }
                            codec.releaseOutputBuffer(index, false)
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                        }
                    }
                }
            }
        } finally {
            runCatching { codec.stop() }
            codec.release()
            if (muxerStarted) muxer?.stop()
            muxer?.release()
        }
    }

    /** Whether the new file opens as AAC audio of about the right length. */
    private fun readsBack(file: File, expectedUs: Long): Boolean {
        if (!file.isFile || file.length() == 0L) return false
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.path)
            if (extractor.trackCount != 1) return false
            val format = extractor.getTrackFormat(0)
            if (format.getString(MediaFormat.KEY_MIME) != MediaFormat.MIMETYPE_AUDIO_AAC) return false
            val duration = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else return false
            return abs(duration - expectedUs) <= maxOf(500_000L, expectedUs / 50)
        } finally {
            extractor.release()
        }
    }

    /** Where the samples are in a 16-bit PCM WAV file. */
    internal class PcmFile(val file: File, val rate: Int, val channels: Int, val dataOffset: Long, val dataBytes: Long) {
        val durationUs: Long get() = dataBytes / (2 * channels) * 1_000_000L / rate

        companion object {
            fun open(file: File): PcmFile {
                RandomAccessFile(file, "r").use { f ->
                    val header = ByteArray(12)
                    f.readFully(header)
                    require(String(header, 0, 4, Charsets.US_ASCII) == "RIFF" && String(header, 8, 4, Charsets.US_ASCII) == "WAVE") { "not a WAV file" }
                    var rate = 0
                    var channels = 0
                    var bits = 0
                    val chunkHeader = ByteArray(8)
                    while (f.filePointer + 8 <= f.length()) {
                        f.readFully(chunkHeader)
                        val id = String(chunkHeader, 0, 4, Charsets.US_ASCII)
                        val size = ByteBuffer.wrap(chunkHeader, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xffffffffL
                        if (id == "fmt ") {
                            val fmt = ByteArray(16)
                            f.readFully(fmt)
                            val b = ByteBuffer.wrap(fmt).order(ByteOrder.LITTLE_ENDIAN)
                            require(b.getShort(0).toInt() == 1) { "not PCM" }
                            channels = b.getShort(2).toInt()
                            rate = b.getInt(4)
                            bits = b.getShort(14).toInt()
                            f.seek(f.filePointer + size - 16 + (size and 1))
                        } else if (id == "data") {
                            require(bits == 16 && rate > 0 && channels in 1..2) { "unsupported WAV ($bits-bit, $channels channels)" }
                            val available = f.length() - f.filePointer
                            val bytes = if (size == 0L || size > available) available else size
                            return PcmFile(file, rate, channels, f.filePointer, bytes)
                        } else {
                            f.seek(f.filePointer + size + (size and 1))
                        }
                    }
                }
                throw IllegalArgumentException("no audio in the WAV file")
            }
        }
    }
}
