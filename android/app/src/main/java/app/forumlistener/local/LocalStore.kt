package app.forumlistener.local

import app.forumlistener.digest.iso
import app.forumlistener.digest.newId
import java.io.File
import java.io.IOException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/*
 * Phone-only mode keeps what the server's SQLite database keeps (listener/store.py), as one JSON
 * file of small rows plus files for the big things: capture bundles, normalized snapshots, each
 * version of each digest, episode audio and transcripts. Every method mirrors the store method of
 * the same name, including its ordering, so the screens see the same lists as from a server.
 */

@Serializable
data class ThreadRow(
    val id: String,
    val subreddit: String,
    val title: String,
    val url: String,
    val author: String? = null,
    val createdUtc: Double? = null,
    val firstSeen: String,
    val updatedAt: String,
)

@Serializable
data class SnapshotRow(
    val id: String,
    val threadId: String,
    val capturedAt: String,
    val source: String,
    val mode: String,
    val sort: String? = null,
    val commentCount: Int,
    val reportedCount: Int? = null,
    val unexpandedCount: Int = 0,
    val partial: Boolean = false,
    val focusCommentId: String? = null,
    val createdAt: String,
)

@Serializable
data class VersionRow(val version: Int, val editedBy: String, val note: String? = null, val createdAt: String)

@Serializable
data class DigestRow(
    val id: String,
    val snapshotId: String,
    val threadId: String,
    val jobId: String? = null,
    val title: String,
    val options: JsonObject = JsonObject(emptyMap()),
    val currentVersion: Int = 1,
    val engine: String? = null,
    val status: String = "ready",
    val createdAt: String,
    val updatedAt: String,
    val versions: List<VersionRow> = emptyList(),
)

/** A digest row as `get_digest` returns it: [version] is the one asked for, [editedBy] its author. */
data class DigestMeta(val row: DigestRow, val version: Int, val editedBy: String)

@Serializable
data class JobRow(
    val id: String,
    val kind: String,
    val status: String = "queued",
    val snapshotId: String? = null,
    val digestId: String? = null,
    val options: JsonObject = JsonObject(emptyMap()),
    val stage: String? = null,
    val progress: Double = 0.0,
    val message: String = "",
    val error: String? = null,
    val result: JsonObject = JsonObject(emptyMap()),
    val costUsd: Double = 0.0,
    val createdAt: String,
    val updatedAt: String,
    val finishedAt: String? = null,
) {
    val active: Boolean get() = status in ACTIVE_JOB_STATES
    val finished: Boolean get() = status in FINISHED_JOB_STATES
}

val ACTIVE_JOB_STATES = setOf("queued", "running", "cancelling")
val FINISHED_JOB_STATES = setOf("done", "failed", "cancelled")

@Serializable
data class LogRow(val id: Long, val jobId: String, val ts: String, val level: String, val stage: String? = null, val message: String)

@Serializable
data class EpisodeRow(
    val id: String,
    val digestId: String,
    val digestVersion: Int,
    val title: String,
    val description: String = "",
    /** File names inside the episode's folder (media/<id>/). */
    val audioFile: String,
    val vttFile: String? = null,
    val chaptersFile: String? = null,
    val durationS: Double,
    val sizeBytes: Long,
    val mime: String,
    val engine: String? = null,
    val voices: Map<String, String> = emptyMap(),
    val loudnessLufs: Double? = null,
    val inFeed: Boolean = false,
    val createdAt: String,
)

@Serializable
data class PlaybackRow(
    val episodeId: String,
    val positionS: Double,
    val durationS: Double? = null,
    val finished: Boolean = false,
    val device: String? = null,
    val updatedAt: String,
)

@Serializable
data class CostTotals(val calls: Int = 0, val inputTokens: Long = 0, val outputTokens: Long = 0, val usd: Double = 0.0)

@Serializable
private data class LocalDb(
    val format: Int = 1,
    val threads: List<ThreadRow> = emptyList(),
    val snapshots: List<SnapshotRow> = emptyList(),
    val digests: List<DigestRow> = emptyList(),
    val jobs: List<JobRow> = emptyList(),
    val logs: List<LogRow> = emptyList(),
    val episodes: List<EpisodeRow> = emptyList(),
    val playback: List<PlaybackRow> = emptyList(),
    val settings: Map<String, String> = emptyMap(),
    val costs: CostTotals = CostTotals(),
    val nextLogId: Long = 1,
)

internal val LocalJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}

class LocalStore(val root: File) {
    val capturesDir = File(root, "captures")
    val snapshotsDir = File(root, "snapshots")
    val digestsDir = File(root, "digests")
    val mediaDir = File(root, "media")
    val artifactsDir = File(root, "artifacts")
    private val dbFile = File(root, "db.json")
    private val lock = Any()
    private var db: LocalDb

    init {
        for (dir in listOf(root, capturesDir, snapshotsDir, digestsDir, mediaDir, artifactsDir)) dir.mkdirs()
        db = try {
            if (dbFile.isFile) LocalJson.decodeFromString(LocalDb.serializer(), dbFile.readText()) else LocalDb()
        } catch (e: Exception) {
            // Unreadable (a write cut short by a crash is replaced atomically, so this is rare): keep a copy, start over.
            dbFile.copyTo(File(root, "db.unreadable-${System.currentTimeMillis()}.json"), overwrite = true)
            LocalDb()
        }
    }

    private inline fun <T> read(block: LocalDb.() -> T): T = synchronized(lock) { db.block() }

    private inline fun <T> write(persist: Boolean = true, block: (LocalDb) -> Pair<LocalDb, T>): T = synchronized(lock) {
        val (next, value) = block(db)
        db = next
        if (persist) save()
        value
    }

    private fun save() {
        val tmp = File(root, "db.json.tmp")
        tmp.writeText(LocalJson.encodeToString(LocalDb.serializer(), db))
        if (!tmp.renameTo(dbFile)) throw IOException("Couldn't save the library on this phone.")
    }

    /** Writes anything not yet saved (job progress is kept in memory between state changes). */
    fun flush() = synchronized(lock) { save() }

    // ------------------------------------------------------------------ settings
    fun getSetting(key: String): String? = read { settings[key] }

    fun setSetting(key: String, value: String) = write { it.copy(settings = it.settings + (key to value)) to Unit }

    fun deleteSetting(key: String) = write { it.copy(settings = it.settings - key) to Unit }

    // ------------------------------------------------------------------- threads
    fun upsertThread(id: String, subreddit: String, title: String, url: String, author: String?, createdUtc: Double?) = write { d ->
        val now = iso()
        val existing = d.threads.firstOrNull { it.id == id }
        val row = ThreadRow(id, subreddit, title, url, author, createdUtc, firstSeen = existing?.firstSeen ?: now, updatedAt = now)
        d.copy(threads = d.threads.filterNot { it.id == id } + row) to Unit
    }

    fun getThread(id: String): ThreadRow? = read { threads.firstOrNull { it.id == id } }

    fun listThreads(): List<ThreadRow> = read { threads.asReversed().sortedByDescending { it.updatedAt } }

    /** Deletes a thread and everything made from it, files included. */
    fun deleteThread(threadId: String) {
        val doomed = write { d ->
            val snapshotIds = d.snapshots.filter { it.threadId == threadId }.mapTo(HashSet()) { it.id }
            val digestIds = d.digests.filter { it.threadId == threadId }.mapTo(HashSet()) { it.id }
            val episodeIds = d.episodes.filter { it.digestId in digestIds }.mapTo(HashSet()) { it.id }
            val jobIds = d.jobs.filter { it.snapshotId in snapshotIds || it.digestId in digestIds }.mapTo(HashSet()) { it.id }
            val next = d.copy(
                threads = d.threads.filterNot { it.id == threadId },
                snapshots = d.snapshots.filterNot { it.id in snapshotIds },
                digests = d.digests.filterNot { it.id in digestIds },
                episodes = d.episodes.filterNot { it.id in episodeIds },
                playback = d.playback.filterNot { it.episodeId in episodeIds },
                jobs = d.jobs.filterNot { it.id in jobIds },
                logs = d.logs.filterNot { it.jobId in jobIds },
            )
            next to Triple(snapshotIds, digestIds, episodeIds)
        }
        val (snapshotIds, digestIds, episodeIds) = doomed
        snapshotIds.forEach { id ->
            bundleFile(id).delete()
            snapshotFile(id).delete()
        }
        digestIds.forEach { id -> File(digestsDir, id).deleteRecursively() }
        episodeIds.forEach { id -> episodeDir(id).deleteRecursively() }
    }

    // ----------------------------------------------------------------- snapshots
    fun bundleFile(snapshotId: String) = File(capturesDir, "$snapshotId.json.gz")
    fun snapshotFile(snapshotId: String) = File(snapshotsDir, "$snapshotId.json")

    fun addSnapshot(row: SnapshotRow) = write { d -> d.copy(snapshots = d.snapshots.filterNot { it.id == row.id } + row) to Unit }

    fun getSnapshot(id: String): SnapshotRow? = read { snapshots.firstOrNull { it.id == id } }

    fun listSnapshots(threadId: String): List<SnapshotRow> = read {
        snapshots.filter { it.threadId == threadId }.asReversed()
            .sortedWith(compareByDescending<SnapshotRow> { it.capturedAt }.thenByDescending { it.createdAt })
    }

    fun previousSnapshot(snapshotId: String): SnapshotRow? = read {
        val snap = snapshots.firstOrNull { it.id == snapshotId } ?: return@read null
        snapshots.filter { it.threadId == snap.threadId && it.id != snapshotId && it.capturedAt < snap.capturedAt }
            .maxByOrNull { it.capturedAt }
    }

    // ---------------------------------------------------------------------- jobs
    fun createJob(kind: String, snapshotId: String?, options: JsonObject, digestId: String? = null): String = write { d ->
        val now = iso()
        val job = JobRow(newId("job_"), kind, "queued", snapshotId, digestId, options, message = "Waiting to start", createdAt = now, updatedAt = now)
        d.copy(jobs = pruneJobs(d.jobs + job)) to job.id
    }

    /** Keeps the last 100 finished jobs (the server keeps them all; a phone has less room). */
    private fun pruneJobs(jobs: List<JobRow>): List<JobRow> {
        val finished = jobs.filter { it.finished }
        if (finished.size <= MAX_FINISHED_JOBS) return jobs
        val drop = finished.sortedBy { it.createdAt }.take(finished.size - MAX_FINISHED_JOBS).mapTo(HashSet()) { it.id }
        return jobs.filterNot { it.id in drop }
    }

    /**
     * Changes a job. Progress alone stays in memory ([persist] false) until the next change of
     * state, since a job that was running when the app stopped is started again anyway.
     */
    fun updateJob(id: String, persist: Boolean = true, change: (JobRow) -> JobRow) = write(persist) { d ->
        d.copy(jobs = d.jobs.map { if (it.id == id) change(it).copy(updatedAt = iso()) else it }) to Unit
    }

    fun getJob(id: String): JobRow? = read { jobs.firstOrNull { it.id == id } }

    fun listJobs(activeOnly: Boolean = false, limit: Int = 50): List<JobRow> = read {
        if (activeOnly) jobs.filter { it.active }.sortedBy { it.createdAt }
        else jobs.asReversed().sortedByDescending { it.createdAt }.take(limit)
    }

    fun claimNextJob(): JobRow? = write { d ->
        val next = d.jobs.filter { it.status == "queued" }.minByOrNull { it.createdAt }
            ?: return@write d to null
        val claimed = next.copy(status = "running", message = "Starting", updatedAt = iso())
        d.copy(jobs = d.jobs.map { if (it.id == next.id) claimed else it }) to claimed
    }

    /** After the app was stopped: finish the jobs that were being cancelled, and queue the running ones again. */
    fun requeueInterruptedJobs(): Int = write { d ->
        val now = iso()
        var resumed = 0
        val jobs = d.jobs.map {
            when (it.status) {
                "cancelling" -> it.copy(status = "cancelled", message = "Cancelled", updatedAt = now, finishedAt = now)
                "running" -> {
                    resumed += 1
                    it.copy(status = "queued", message = "Resuming after restart", updatedAt = now)
                }
                else -> it
            }
        }
        d.copy(jobs = jobs) to resumed
    }

    /** Cancels a queued job now, or asks a running one to stop. Returns the job's new status. */
    fun requestCancel(id: String): String? = write { d ->
        val job = d.jobs.firstOrNull { it.id == id } ?: return@write d to null
        val now = iso()
        val changed = when (job.status) {
            "queued" -> job.copy(status = "cancelled", message = "Cancelled", updatedAt = now, finishedAt = now)
            "running" -> job.copy(status = "cancelling", message = "Stopping…", updatedAt = now)
            else -> return@write d to job.status
        }
        d.copy(jobs = d.jobs.map { if (it.id == id) changed else it }) to changed.status
    }

    fun findActiveJob(kind: String? = null, snapshotId: String? = null, digestId: String? = null): JobRow? = read {
        jobs.asReversed().filter {
            it.active && (kind == null || it.kind == kind) && (snapshotId == null || it.snapshotId == snapshotId) &&
                (digestId == null || it.digestId == digestId)
        }.maxByOrNull { it.createdAt }
    }

    /** Adds a log line. A running job's lines can wait in memory ([persist] false) for its next change of state. */
    fun addJobLog(jobId: String, message: String, level: String = "info", stage: String? = null, persist: Boolean = true) = write(persist) { d ->
        val row = LogRow(d.nextLogId, jobId, iso(), level, stage, message)
        val logs = (d.logs + row).let { all ->
            val keep = d.jobs.mapTo(HashSet()) { it.id } + jobId
            all.filter { it.jobId in keep }
        }
        d.copy(logs = logs, nextLogId = d.nextLogId + 1) to Unit
    }

    fun jobLogs(jobId: String, afterId: Long = 0, limit: Int = 500): List<LogRow> = read {
        logs.filter { it.jobId == jobId && it.id > afterId }.take(limit)
    }

    // -------------------------------------------------------------------- digests
    private fun versionFile(digestId: String, version: Int) = File(File(digestsDir, digestId), "v$version.json")

    fun createDigest(
        snapshotId: String,
        threadId: String,
        jobId: String?,
        title: String,
        options: JsonObject,
        docJson: String,
        engine: String?,
        status: String = "ready",
    ): String {
        val id = newId("dg_")
        writeAtomically(versionFile(id, 1), docJson)
        write { d ->
            val now = iso()
            val row = DigestRow(id, snapshotId, threadId, jobId, title, options, 1, engine, status, now, now,
                listOf(VersionRow(1, "pipeline", "Generated", now)))
            d.copy(digests = d.digests + row) to Unit
        }
        return id
    }

    /** Saves [docJson] as the digest's next version and returns its number. Throws NoSuchElementException. */
    fun saveDigestVersion(digestId: String, docJson: String, editedBy: String, note: String? = null, status: String? = null): Int =
        synchronized(lock) {
            val row = db.digests.firstOrNull { it.id == digestId } ?: throw NoSuchElementException(digestId)
            val version = row.currentVersion + 1
            writeAtomically(versionFile(digestId, version), docJson)
            val now = iso()
            write { d ->
                d.copy(digests = d.digests.map {
                    if (it.id != digestId) it
                    else it.copy(currentVersion = version, updatedAt = now, status = status ?: it.status,
                        versions = it.versions + VersionRow(version, editedBy, note, now))
                }) to version
            }
        }

    fun setDigestStatus(digestId: String, status: String) = write { d ->
        d.copy(digests = d.digests.map { if (it.id == digestId) it.copy(status = status, updatedAt = iso()) else it }) to Unit
    }

    /** The digest's row and the JSON of [version] (its current version by default), or null. */
    fun getDigest(digestId: String, version: Int? = null): Pair<DigestMeta, String>? {
        val row = read { digests.firstOrNull { it.id == digestId } } ?: return null
        val wanted = version ?: row.currentVersion
        val ver = row.versions.firstOrNull { it.version == wanted } ?: return null
        val file = versionFile(digestId, wanted)
        if (!file.isFile) return null
        return DigestMeta(row, wanted, ver.editedBy) to file.readText()
    }

    fun getDigestRow(digestId: String): DigestRow? = read { digests.firstOrNull { it.id == digestId } }

    fun listDigestVersions(digestId: String): List<VersionRow> =
        read { digests.firstOrNull { it.id == digestId }?.versions.orEmpty().sortedByDescending { it.version } }

    /** Library rows, newest change first, with their thread's subreddit and the capture's time and size. */
    fun listDigests(threadId: String? = null, query: String? = null, limit: Int = 100): List<LibraryRow> = read {
        val byThread = threads.associateBy { it.id }
        val bySnapshot = snapshots.associateBy { it.id }
        digests.asReversed().mapNotNull { d ->
            val thread = byThread[d.threadId] ?: return@mapNotNull null
            val snap = bySnapshot[d.snapshotId] ?: return@mapNotNull null
            LibraryRow(d, thread.subreddit, thread.url, snap.capturedAt, snap.commentCount)
        }.filter { r ->
            (threadId == null || r.digest.threadId == threadId) &&
                (query == null || r.digest.title.contains(query, ignoreCase = true) || r.subreddit.contains(query, ignoreCase = true))
        }.sortedByDescending { it.digest.updatedAt }.take(limit)
    }

    fun deleteDigest(digestId: String) {
        val episodeIds = write { d ->
            val episodes = d.episodes.filter { it.digestId == digestId }.mapTo(HashSet()) { it.id }
            d.copy(
                digests = d.digests.filterNot { it.id == digestId },
                episodes = d.episodes.filterNot { it.id in episodes },
                playback = d.playback.filterNot { it.episodeId in episodes },
            ) to episodes
        }
        File(digestsDir, digestId).deleteRecursively()
        episodeIds.forEach { episodeDir(it).deleteRecursively() }
    }

    // ------------------------------------------------------------------- episodes
    fun episodeDir(episodeId: String) = File(mediaDir, episodeId)
    fun episodeFile(episode: EpisodeRow, name: String?): File? = name?.let { File(episodeDir(episode.id), it) }
    private fun timingsFile(episodeId: String) = File(episodeDir(episodeId), "timings.json")

    fun addEpisode(row: EpisodeRow, timings: JsonObject) {
        writeAtomically(timingsFile(row.id), LocalJson.encodeToString(JsonObject.serializer(), timings))
        write { d -> d.copy(episodes = d.episodes + row) to Unit }
    }

    fun getEpisode(id: String): EpisodeRow? = read { episodes.firstOrNull { it.id == id } }

    fun episodeTimings(id: String): JsonObject = try {
        LocalJson.decodeFromString(JsonObject.serializer(), timingsFile(id).readText())
    } catch (e: Exception) {
        JsonObject(emptyMap())
    }

    fun listEpisodes(digestId: String? = null, limit: Int = 200): List<EpisodeRow> = read {
        episodes.asReversed().filter { digestId == null || it.digestId == digestId }.sortedByDescending { it.createdAt }.take(limit)
    }

    fun latestEpisode(digestId: String): EpisodeRow? = listEpisodes(digestId, 1).firstOrNull()

    fun setEpisodeInFeed(id: String, inFeed: Boolean) =
        write { d -> d.copy(episodes = d.episodes.map { if (it.id == id) it.copy(inFeed = inFeed) else it }) to Unit }

    fun deleteEpisode(id: String) {
        write { d -> d.copy(episodes = d.episodes.filterNot { it.id == id }, playback = d.playback.filterNot { it.episodeId == id }) to Unit }
        episodeDir(id).deleteRecursively()
    }

    // ------------------------------------------------------------------- playback
    fun setPlayback(episodeId: String, positionS: Double, durationS: Double?, finished: Boolean, device: String?): PlaybackRow = write { d ->
        val row = PlaybackRow(episodeId, positionS, durationS, finished, device, iso())
        d.copy(playback = d.playback.filterNot { it.episodeId == episodeId } + row) to row
    }

    fun getPlayback(episodeId: String): PlaybackRow? = read { playback.firstOrNull { it.episodeId == episodeId } }

    // ---------------------------------------------------------------------- costs
    fun addCost(inputTokens: Long, outputTokens: Long, usd: Double) = write { d ->
        val c = d.costs
        d.copy(costs = CostTotals(c.calls + 1, c.inputTokens + inputTokens, c.outputTokens + outputTokens, c.usd + usd)) to Unit
    }

    fun costSummary(): CostTotals = read { costs }

    // ---------------------------------------------------------------------- files
    fun writeAtomically(file: File, text: String) = writeAtomically(file, text.encodeToByteArray())

    fun writeAtomically(file: File, bytes: ByteArray) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, ".${file.name}.tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(file)) {
            file.delete()
            if (!tmp.renameTo(file)) throw IOException("Couldn't save ${file.name} on this phone.")
        }
    }

    private companion object {
        const val MAX_FINISHED_JOBS = 100
    }
}

/** A row of `list_digests`: the digest with its thread's subreddit and URL, and its capture's time and size. */
data class LibraryRow(val digest: DigestRow, val subreddit: String, val threadUrl: String, val capturedAt: String, val commentCount: Int)

internal fun <T> KSerializer<T>.decodeFile(file: File): T = LocalJson.decodeFromString(this, file.readText())
