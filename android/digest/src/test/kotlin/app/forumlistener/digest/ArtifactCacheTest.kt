package app.forumlistener.digest

import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The stage-output cache (listener/artifacts.py). */
class ArtifactCacheTest {
    private val dir: File = Files.createTempDirectory("artifacts").toFile()

    @After
    fun cleanUp() {
        dir.deleteRecursively()
    }

    private val value = JsonObject(mapOf("text" to JsonPrimitive("Café “quoted”"), "n" to JsonPrimitive(1.5), "none" to JsonNull))

    @Test
    fun storesAndReadsJson() {
        val cache = ArtifactCache(dir)
        val key = ArtifactCache.key("extract", JsonPrimitive("2"), JsonObject(mapOf("engine" to JsonPrimitive("claude"))))
        assertNull(cache.getJson("extract", key))
        assertEquals(1, cache.misses)
        cache.putJson("extract", key, value)
        val file = File(dir, "extract/${key.take(2)}/$key.json")
        assertTrue(file.isFile)
        assertEquals(value, cache.getJson("extract", key))
        assertEquals(1, cache.hits)
        assertEquals(file, cache.path("extract", key))
        assertTrue("no temporary files are left", file.parentFile.listFiles()!!.all { it == file })
    }

    @Test
    fun keysAreHashesOfTheParts() {
        val parts = arrayOf(JsonPrimitive("2"), JsonPrimitive("t3_abc"), JsonNull)
        val expected = hashObj(JsonArray(listOf(JsonPrimitive("analysis"), *parts)))
        assertEquals(expected, ArtifactCache.key("analysis", *parts))
        assertEquals(64, expected.length)
    }

    @Test
    fun aDamagedFileIsAMiss() {
        val cache = ArtifactCache(dir)
        val key = "ab" + "0".repeat(62)
        cache.path("judge", key).apply { parentFile.mkdirs() }.writeText("{not json")
        assertNull(cache.getJson("judge", key))
        assertEquals(1, cache.misses)
        assertEquals(0, cache.hits)
    }

    @Test
    fun withoutADirectoryNothingIsStored() {
        val cache = ArtifactCache(null)
        assertFalse(cache.enabled)
        cache.putJson("write", "k", value)
        assertNull(cache.getJson("write", "k"))
        cache.putBytes("audio", "k", "mp3", byteArrayOf(1, 2))
        assertNull(cache.getBytes("audio", "k", "mp3"))
        val disabled = ArtifactCache(dir, enabled = false)
        disabled.putJson("write", "k", value)
        assertNull(disabled.getJson("write", "k"))
        assertTrue(dir.listFiles()!!.isEmpty())
    }

    @Test
    fun storesBytes() {
        val cache = ArtifactCache(dir)
        val data = ByteArray(1000) { it.toByte() }
        cache.putBytes("audio", "cd12", "mp3", data)
        assertArrayEquals(data, cache.getBytes("audio", "cd12", "mp3"))
        assertTrue(File(dir, "audio/cd/cd12.mp3").isFile)
        assertNull(cache.getBytes("audio", "cd13", "mp3"))
    }

    @Test
    fun writersDontSeeHalfAFile() {
        val cache = ArtifactCache(dir)
        val big = JsonObject(mapOf("text" to JsonPrimitive("x".repeat(200_000))))
        val pool = Executors.newFixedThreadPool(4)
        val reads = (1..40).map { n ->
            pool.submit<Boolean> {
                if (n % 2 == 0) {
                    cache.putJson("write", "ee99", big)
                    true
                } else {
                    cache.getJson("write", "ee99").let { it == null || it == big }
                }
            }
        }
        pool.shutdown()
        assertTrue(pool.awaitTermination(1, TimeUnit.MINUTES))
        assertTrue(reads.all { it.get() })
        assertEquals(big, cache.getJson("write", "ee99"))
    }
}
