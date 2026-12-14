package app.forumlistener.local

import app.forumlistener.digest.DigestJson
import app.forumlistener.digest.normalizeWs
import app.forumlistener.digest.schema.DigestDoc
import app.forumlistener.digest.schema.Sentence
import app.forumlistener.digest.thread.CaptureException
import app.forumlistener.digest.thread.MAX_BUNDLE_BYTES
import app.forumlistener.digest.thread.ThreadSnapshot
import app.forumlistener.digest.thread.loadBundleBytes
import app.forumlistener.digest.thread.normalizeBundle
import app.forumlistener.digest.thread.parseBytes
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/*
 * listener/services.py for phone-only mode: importing captures, loading snapshots and digests,
 * starting jobs, the review page's edits, preferences and favorites.
 */

/** An edit that can't be applied (unknown sentence, empty text, ...); the message is for the user. */
class EditException(message: String) : IllegalArgumentException(message)

data class ImportResult(
    val snapshotId: String,
    val threadId: String,
    val title: String,
    val subreddit: String,
    val commentCount: Int,
    val reportedCount: Int? = null,
    val duplicate: Boolean = false,
    val warnings: List<String> = emptyList(),
)

internal fun decodeDoc(json: String): DigestDoc = DigestJson.decodeFromString(DigestDoc.serializer(), json)
internal fun encodeDoc(doc: DigestDoc): String = DigestJson.encodeToString(DigestDoc.serializer(), doc)

class LocalServices(val store: LocalStore) {
    private val snapshots = object : LinkedHashMap<String, ThreadSnapshot>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ThreadSnapshot>?) = size > 4
    }

    // -------------------------------------------------------------------- captures
    /** Validates, normalizes and stores a capture bundle. Throws [CaptureException] with a message for the user. */
    fun importCapture(data: ByteArray, source: String): ImportResult {
        if (data.size > MAX_BUNDLE_BYTES) throw CaptureException("The file is larger than 64 MB.")
        val bundle = loadBundleBytes(data, source)
        val snapshot = try {
            normalizeBundle(bundle)
        } catch (e: CaptureException) {
            throw e
        } catch (e: RuntimeException) {
            throw CaptureException("The capture could not be read (${e.javaClass.simpleName}: ${e.message}).")
        }
        val bundleFile = store.bundleFile(snapshot.id)
        if (!bundleFile.isFile) {
            val raw = DigestJson.encodeToString(JsonObject.serializer(), bundle).encodeToByteArray()
            store.writeAtomically(bundleFile, gzip(raw))
        }
        return storeSnapshot(snapshot)
    }

    /** Saves a normalized snapshot and its thread ([importCapture] keeps the raw capture too). */
    internal fun storeSnapshot(snapshot: ThreadSnapshot): ImportResult {
        val existing = store.getSnapshot(snapshot.id)
        store.writeAtomically(store.snapshotFile(snapshot.id), DigestJson.encodeToString(ThreadSnapshot.serializer(), snapshot))
        val post = snapshot.post
        store.upsertThread(post.id, post.subreddit, post.title, snapshot.url, post.author, post.createdUtc)
        val cov = snapshot.coverage
        if (existing == null) {
            store.addSnapshot(
                SnapshotRow(
                    id = snapshot.id, threadId = post.id, capturedAt = snapshot.capturedAt, source = snapshot.source,
                    mode = cov.mode, sort = snapshot.sort, commentCount = cov.captured, reportedCount = cov.reported,
                    unexpandedCount = cov.unexpandedComments, partial = cov.partial, focusCommentId = cov.focusCommentId,
                    createdAt = app.forumlistener.digest.iso(),
                ),
            )
        }
        synchronized(snapshots) { snapshots[snapshot.id] = snapshot }
        return ImportResult(snapshot.id, post.id, post.title, post.subreddit, cov.captured, cov.reported, existing != null, snapshot.warnings.toList())
    }

    /** The normalized snapshot, from memory, its JSON file, or its raw bundle. Throws NoSuchElementException. */
    fun loadSnapshot(snapshotId: String): ThreadSnapshot {
        val meta = store.getSnapshot(snapshotId) ?: throw NoSuchElementException(snapshotId)
        synchronized(snapshots) { snapshots[snapshotId] }?.let { return it }
        val file = store.snapshotFile(snapshotId)
        val snapshot = if (file.isFile) {
            DigestJson.decodeFromString(ThreadSnapshot.serializer(), file.readText())
        } else {
            // The normalized file is gone: rebuild it from the raw capture.
            val bundle = parseBytes(store.bundleFile(meta.id).readBytes()).jsonObject
            normalizeBundle(bundle).also {
                it.id = snapshotId
                store.writeAtomically(file, DigestJson.encodeToString(ThreadSnapshot.serializer(), it))
            }
        }
        synchronized(snapshots) { snapshots[snapshotId] = snapshot }
        return snapshot
    }

    fun previousSnapshot(snapshotId: String): ThreadSnapshot? {
        val meta = store.previousSnapshot(snapshotId) ?: return null
        return try {
            loadSnapshot(meta.id)
        } catch (e: Exception) {
            null
        }
    }

    // --------------------------------------------------------------------- digests
    /** The digest's row and document. Throws NoSuchElementException if either is gone. */
    fun loadDigest(digestId: String, version: Int? = null): Pair<DigestMeta, DigestDoc> {
        val (meta, json) = store.getDigest(digestId, version) ?: throw NoSuchElementException(digestId)
        return meta to decodeDoc(json)
    }

    fun saveDigest(digestId: String, doc: DigestDoc, editedBy: String = "user", note: String? = null, status: String? = null): Int =
        store.saveDigestVersion(digestId, encodeDoc(doc), editedBy, note, status)

    // ------------------------------------------------------------------------ jobs
    /** Queues a job, or returns the matching one that is already queued or running. */
    fun startJob(kind: String, snapshotId: String? = null, digestId: String? = null, options: JsonObject = JsonObject(emptyMap())): String {
        val existing = store.findActiveJob(kind, snapshotId, digestId)
        if (existing != null && existing.options == options && existing.status != "cancelling") return existing.id
        return store.createJob(kind, snapshotId, options, digestId)
    }

    fun startDigest(snapshotId: String, options: JsonObject): String {
        store.getSnapshot(snapshotId) ?: throw NoSuchElementException(snapshotId)
        return startJob("digest", snapshotId = snapshotId, options = options)
    }

    fun startAudio(digestId: String): String {
        val row = store.getDigestRow(digestId) ?: throw NoSuchElementException(digestId)
        return startJob("audio", snapshotId = row.snapshotId, digestId = digestId)
    }

    fun startSectionRewrite(digestId: String, sectionId: String, instruction: String): String {
        val row = store.getDigestRow(digestId) ?: throw NoSuchElementException(digestId)
        val clean = instruction.trim().let { it.substring(0, it.offsetByCodePoints(0, minOf(500, it.codePointCount(0, it.length)))) }
        return startJob("section", row.snapshotId, digestId, jsonOf("section_id" to sectionId, "instruction" to clean))
    }

    fun startScriptRebuild(digestId: String): String {
        val row = store.getDigestRow(digestId) ?: throw NoSuchElementException(digestId)
        return startJob("script", snapshotId = row.snapshotId, digestId = digestId)
    }

    fun retryJob(jobId: String): String {
        val job = store.getJob(jobId) ?: throw NoSuchElementException(jobId)
        return startJob(job.kind, job.snapshotId, job.digestId, job.options)
    }

    /** Releases a held digest and queues its audio. */
    fun approveDigest(digestId: String): String {
        store.setDigestStatus(digestId, "ready")
        return startAudio(digestId)
    }

    // ----------------------------------------------------------------------- edits
    private fun find(doc: DigestDoc, sentenceId: String): Pair<String, Sentence> =
        doc.allSentences().firstOrNull { it.second.id == sentenceId }
            ?: throw EditException("That sentence is no longer in the digest; reload the page.")

    private fun markScriptStale(doc: DigestDoc, location: String) {
        val script = doc.script
        if (script != null && !location.startsWith("script:")) script.stale = true
    }

    fun editSentence(doc: DigestDoc, sentenceId: String, text: String): String {
        val (location, sentence) = find(doc, sentenceId)
        val clean = normalizeWs(text)
        if (clean.isEmpty()) throw EditException("A sentence can't be empty; delete it instead.")
        if (clean.codePointCount(0, clean.length) > 2000) throw EditException("That sentence is too long (over 2,000 characters).")
        if (clean != sentence.text) {
            sentence.text = clean
            sentence.edited = true
            sentence.flags = sentence.flags.filter { it.source == "user" }.toMutableList()
            sentence.verdict = null
            markScriptStale(doc, location)
        }
        return location
    }

    fun deleteSentence(doc: DigestDoc, sentenceId: String): String {
        val (location, _) = find(doc, sentenceId)
        if (!LocalEngine.removeSentence(doc, sentenceId)) throw EditException("That sentence could not be removed.")
        markScriptStale(doc, location)
        return location
    }

    fun setSectionHidden(doc: DigestDoc, sectionId: String, hidden: Boolean) {
        val section = doc.sections.firstOrNull { it.id == sectionId }
            ?: throw EditException("That section is no longer in the digest; reload the page.")
        if (section.hidden != hidden) {
            section.hidden = hidden
            markScriptStale(doc, sectionId)
        }
    }

    fun moveSection(doc: DigestDoc, sectionId: String, direction: Int) {
        val index = doc.sections.indexOfFirst { it.id == sectionId }
        if (index < 0) throw EditException("That section is no longer in the digest; reload the page.")
        val target = index + if (direction > 0) 1 else -1
        if (target in doc.sections.indices) {
            val moved = doc.sections[index]
            doc.sections[index] = doc.sections[target]
            doc.sections[target] = moved
            markScriptStale(doc, sectionId)
        }
    }

    /**
     * Applies one review-page edit and saves it as a new version. Returns whether the code
     * checks ran again (they need the saved analysis). A missing parameter throws
     * MissingParameter with its name.
     */
    fun applyEdit(engine: LocalEngine, digestId: String, action: String, sentenceId: String?, sectionId: String?, text: String?): Boolean {
        val (_, doc) = loadDigest(digestId)
        fun sentence() = sentenceId ?: throw MissingParameter("sentence_id")
        fun section() = sectionId ?: throw MissingParameter("section_id")
        val note = when (action) {
            "edit_sentence" -> {
                val location = editSentence(doc, sentence(), text.orEmpty())
                if (location.startsWith("script:")) "Edited a script sentence" else "Edited a sentence"
            }
            "delete_sentence" -> {
                val location = deleteSentence(doc, sentence())
                if (location.startsWith("script:")) "Deleted a script sentence" else "Deleted a sentence"
            }
            "hide_section", "show_section" -> {
                setSectionHidden(doc, section(), action == "hide_section")
                (if (action == "hide_section") "Hid" else "Showed") + " a section"
            }
            "move_up", "move_down" -> {
                moveSection(doc, section(), if (action == "move_up") -1 else 1)
                "Moved a section"
            }
            else -> throw EditException("Unknown edit '$action'.")
        }
        val checked = engine.recheck(doc)
        saveDigest(digestId, doc, editedBy = "user", note = note)
        return checked
    }

    fun restoreVersion(digestId: String, version: Int): Int {
        val (_, doc) = loadDigest(digestId, version)
        return saveDigest(digestId, doc, editedBy = "user", note = "Restored version $version")
    }

    // ---------------------------------------------------------------- preferences
    fun preference(key: String): String? = store.getSetting("pref.$key")?.ifEmpty { null }

    fun savePreferences(values: Map<String, Any>) {
        for ((key, value) in values) {
            require(key in PREFERENCES) { "Unknown setting $key." }
            store.setSetting("pref.$key", value.toString())
        }
    }

    /** Settings-page values checked and typed (common.clean_preferences). Throws IllegalArgumentException with a message. */
    fun cleanPreferences(values: JsonObject, voices: Set<String>): Map<String, Any> {
        val out = LinkedHashMap<String, Any>()
        values.strAt("llm")?.takeIf { it.isNotEmpty() }?.let {
            require(it in LLM_CHOICES) { "llm must be one of: ${LLM_CHOICES.joinToString(", ")}." }
            out["llm"] = it
        }
        values.strAt("tts")?.takeIf { it.isNotEmpty() }?.let {
            require(it in TTS_CHOICES) { "tts must be one of: ${TTS_CHOICES.joinToString(", ")}." }
            out["tts"] = it
        }
        for (key in listOf("voice", "voice_b")) {
            val value = values.strAt(key)?.trim().orEmpty()
            if (value.isNotEmpty()) {
                require(VOICE_NAME.matches(value) && (voices.isEmpty() || value in voices)) { "${key.replace('_', ' ')} isn't a voice name." }
                out[key] = value
            }
        }
        for ((key, range) in PREFERENCE_RANGES) {
            val raw = values[key] ?: continue
            if (raw !is JsonPrimitive || raw.content.isBlank() || raw.content == "null") continue
            val number = raw.content.trim().toDoubleOrNull() ?: throw IllegalArgumentException("${key.replace('_', ' ')} must be a number.")
            require(number in range) { "${key.replace('_', ' ')} must be between ${trim(range.start)} and ${trim(range.endInclusive)}." }
            out[key] = number
        }
        return out
    }

    // --------------------------------------------------------------------- options
    /** The options of the previous digest (without its focus), as the next defaults. */
    fun lastOptions(): JsonObject {
        val raw = store.getSetting("last_options") ?: return JsonObject(emptyMap())
        return try {
            JsonObject(DigestJson.parseToJsonElement(raw).jsonObject - "focus")
        } catch (e: Exception) {
            JsonObject(emptyMap())
        }
    }

    fun rememberOptions(options: JsonObject) {
        store.setSetting("last_options", DigestJson.encodeToString(JsonObject.serializer(), JsonObject(options - "focus")))
    }

    // -------------------------------------------------------------------- browse
    fun favorites(): List<String> = try {
        (DigestJson.parseToJsonElement(store.getSetting(FAVORITES) ?: "[]") as JsonArray)
            .mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
            .filter { cleanSubreddit(it) != null }
    } catch (e: Exception) {
        emptyList()
    }

    /** Saves the Browse page's subreddit shortcuts. Throws IllegalArgumentException with a message. */
    fun setFavorites(names: List<String>): List<String> {
        val out = mutableListOf<String>()
        for (raw in names) {
            val name = cleanSubreddit(raw) ?: throw IllegalArgumentException("“$raw” isn't a subreddit name.")
            if (out.none { it.equals(name, ignoreCase = true) }) out += name
        }
        require(out.size <= MAX_FAVORITES) { "Keep it to $MAX_FAVORITES subreddits." }
        store.setSetting(FAVORITES, DigestJson.encodeToString(JsonArray.serializer(), JsonArray(out.map { JsonPrimitive(it) })))
        return out
    }

    // ------------------------------------------------------------------ playback
    fun saveProgress(episodeId: String, positionS: Double, finished: Boolean, device: String?): PlaybackRow {
        val episode = store.getEpisode(episodeId) ?: throw NoSuchElementException(episodeId)
        val duration = episode.durationS
        var position = maxOf(0.0, positionS)
        var done = finished
        if (duration > 0) {
            position = minOf(position, duration)
            done = done || position >= duration - 1.0
        }
        return store.setPlayback(episodeId, Math.round(position * 100) / 100.0, duration.takeIf { it > 0 }, done, device)
    }

    class MissingParameter(val name: String) : RuntimeException(name)

    companion object {
        val PREFERENCES = setOf("llm", "tts", "voice", "voice_b", "speed", "max_cost_usd")
        val LLM_CHOICES = listOf("auto", "anthropic")
        val TTS_CHOICES = listOf("auto", "android")
        val PREFERENCE_RANGES = linkedMapOf("speed" to 0.5..2.0, "max_cost_usd" to 0.0..1000.0)
        private val VOICE_NAME = Regex("[A-Za-z0-9_.#-]{1,96}")
        private const val FAVORITES = "browse_favorites"
        private const val MAX_FAVORITES = 40
        private val SUBREDDIT_NAME = Regex("^[A-Za-z0-9][A-Za-z0-9_]{1,20}$")

        /** "r/AskHistorians", "/r/AskHistorians/" or "AskHistorians" → "AskHistorians" (null if invalid). */
        fun cleanSubreddit(name: String): String? {
            var text = name.trim().trim('/')
            if (text.lowercase().startsWith("r/")) text = text.substring(2)
            return text.takeIf { SUBREDDIT_NAME.matches(it) }
        }

        private fun trim(value: Double): String = if (value % 1.0 == 0.0) value.toLong().toString() else value.toString()

        fun gzip(data: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            GZIPOutputStream(out).use { it.write(data) }
            return out.toByteArray()
        }
    }
}

internal fun JsonElement.asObjectOrEmpty(): JsonObject = this as? JsonObject ?: JsonObject(emptyMap())
