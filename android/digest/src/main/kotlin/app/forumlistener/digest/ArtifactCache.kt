package app.forumlistener.digest

import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/**
 * Content-addressed cache for stage outputs (listener/artifacts.py).
 *
 * Each stage output is stored under a key derived from everything that affects it (stage name, prompt version,
 * model settings, inputs, options). Re-running with identical inputs is free, a job resumes from the first
 * missing output, and an edit only invalidates the stages after it. With a null [dir] nothing is stored.
 *
 * Files: `<dir>/<stage>/<key[:2]>/<key>.json`, written atomically. Safe to use from several threads.
 */
open class ArtifactCache(dir: File?, enabled: Boolean = true) {
    val root: File? = dir
    val enabled: Boolean = enabled && dir != null

    private val hitCount = AtomicInteger()
    private val missCount = AtomicInteger()
    val hits: Int get() = hitCount.get()
    val misses: Int get() = missCount.get()

    fun path(stage: String, key: String, ext: String = "json"): File {
        val root = checkNotNull(root) { "The cache has no directory." }
        return File(File(File(root, stage), key.take(2)), "$key.$ext")
    }

    open fun getJson(stage: String, key: String): JsonElement? {
        if (!enabled) return null
        val file = path(stage, key)
        if (!file.isFile) {
            missCount.incrementAndGet()
            return null
        }
        val value = try {
            Json.parseToJsonElement(file.readText(Charsets.UTF_8))
        } catch (e: IOException) {
            null
        } catch (e: SerializationException) {
            null
        }
        if (value == null) missCount.incrementAndGet() else hitCount.incrementAndGet()
        return value
    }

    open fun putJson(stage: String, key: String, value: JsonElement) {
        if (!enabled) return
        atomicWrite(path(stage, key), value.toString().toByteArray(Charsets.UTF_8))
    }

    fun getBytes(stage: String, key: String, ext: String): ByteArray? {
        if (!enabled) return null
        val file = path(stage, key, ext)
        return if (file.isFile) file.readBytes() else null
    }

    fun putBytes(stage: String, key: String, ext: String, data: ByteArray) {
        if (enabled) atomicWrite(path(stage, key, ext), data)
    }

    companion object {
        /** hash_obj([stage, *parts]). */
        fun key(stage: String, vararg parts: JsonElement): String =
            hashObj(JsonArray(listOf<JsonElement>(JsonPrimitive(stage)) + parts))

        /** Writes to a temporary file next to [file], then renames it over [file]. */
        fun atomicWrite(file: File, data: ByteArray) {
            val dir = file.absoluteFile.parentFile
            dir.mkdirs()
            val tmp = File.createTempFile(".tmp-", null, dir)
            try {
                tmp.writeBytes(data)
                try {
                    Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE)
                } catch (e: AtomicMoveNotSupportedException) {
                    Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            } catch (e: Throwable) {
                tmp.delete()
                throw e
            }
        }
    }
}
