package app.forumlistener.local

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

@RunWith(AndroidJUnit4::class)
class M4aEncoderTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun tone(seconds: Double, rate: Int = 16_000) =
        FloatArray((rate * seconds).toInt()) { (0.2 * sin(2 * PI * 220 * it / rate)).toFloat() }

    @Test fun keepsTheWavWhenThePhoneCannotEncodeIt() {
        // Robolectric has no AAC encoder, so this is the fallback: no exception and no half-written file.
        val wav = tmp.newFile("episode.wav").apply { writeBytes(FakeVoices.wav(tone(1.0), 16_000)) }
        val out = File(tmp.root, "episode.m4a")
        assertNull(M4aEncoder.encode(wav, out))
        assertFalse(out.exists())
        assertTrue(wav.isFile)
    }

    @Test fun givesNullForFilesThatAreNotWav() {
        val bad = tmp.newFile("bad.wav").apply { writeBytes("not audio at all".toByteArray()) }
        assertNull(M4aEncoder.encode(bad, File(tmp.root, "bad.m4a")))
        assertNull(M4aEncoder.encode(File(tmp.root, "missing.wav"), File(tmp.root, "missing.m4a")))
    }

    @Test fun findsTheSamplesInAPlainWavFile() {
        val wav = tmp.newFile("a.wav").apply { writeBytes(FakeVoices.wav(tone(0.5, 24_000), 24_000)) }
        val pcm = M4aEncoder.PcmFile.open(wav)
        assertEquals(24_000, pcm.rate)
        assertEquals(1, pcm.channels)
        assertEquals(44L, pcm.dataOffset)
        assertEquals(24_000L, pcm.dataBytes)
        assertEquals(500_000L, pcm.durationUs)
    }

    @Test fun skipsOtherChunksAndOddSizes() {
        // A longer fmt chunk, an odd-sized LIST chunk (padded to even) and a data chunk whose size was never filled in,
        // as some text-to-speech engines write while streaming.
        val samples = ByteArray(32_000) { (it % 7).toByte() }
        val bytes = ByteArrayOutputStream().apply {
            write("RIFF".toByteArray()); write(le32(0)); write("WAVE".toByteArray())
            write("fmt ".toByteArray()); write(le32(18))
            write(ByteBuffer.allocate(18).order(ByteOrder.LITTLE_ENDIAN).putShort(1).putShort(1).putInt(16_000).putInt(32_000).putShort(2).putShort(16).putShort(0).array())
            write("LIST".toByteArray()); write(le32(5)); write(byteArrayOf(1, 2, 3, 4, 5, 0))
            write("data".toByteArray()); write(le32(0))
            write(samples)
        }.toByteArray()
        val wav = tmp.newFile("b.wav").apply { writeBytes(bytes) }
        val pcm = M4aEncoder.PcmFile.open(wav)
        assertEquals(16_000, pcm.rate)
        assertEquals((bytes.size - samples.size).toLong(), pcm.dataOffset)
        assertEquals(samples.size.toLong(), pcm.dataBytes)
        assertEquals(1_000_000L, pcm.durationUs)
    }

    @Test fun refusesFormatsItCannotEncode() {
        val eightBit = ByteArrayOutputStream().apply {
            write("RIFF".toByteArray()); write(le32(0)); write("WAVE".toByteArray())
            write("fmt ".toByteArray()); write(le32(16))
            write(ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putShort(1).putShort(1).putInt(8_000).putInt(8_000).putShort(1).putShort(8).array())
            write("data".toByteArray()); write(le32(4)); write(byteArrayOf(1, 2, 3, 4))
        }.toByteArray()
        val wav = tmp.newFile("c.wav").apply { writeBytes(eightBit) }
        assertThrows(IllegalArgumentException::class.java) { M4aEncoder.PcmFile.open(wav) }
    }

    private fun le32(v: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()
}
