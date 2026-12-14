package app.forumlistener.local

import android.util.Log
import app.forumlistener.digest.audio.EpisodeSpec
import app.forumlistener.digest.audio.SpokenChapter
import app.forumlistener.digest.audio.SpokenSegment
import app.forumlistener.digest.audio.SpokenSentence
import app.forumlistener.digest.audio.renderEpisode
import app.forumlistener.digest.audio.timingsJson
import app.forumlistener.digest.iso
import app.forumlistener.digest.llm.BudgetExceeded
import app.forumlistener.digest.llm.EngineError
import app.forumlistener.digest.llm.Usage
import app.forumlistener.digest.newId
import app.forumlistener.digest.pipeline.Analysis
import app.forumlistener.digest.pipeline.Cancelled
import app.forumlistener.digest.pipeline.DigestOptions
import app.forumlistener.digest.pipeline.Pipeline
import app.forumlistener.digest.pipeline.Reporter
import app.forumlistener.digest.pipeline.SpeechState
import app.forumlistener.digest.pipeline.renderText
import app.forumlistener.digest.pyFixed
import app.forumlistener.digest.pyRound
import app.forumlistener.digest.pyStrip
import app.forumlistener.digest.schema.DigestDoc
import app.forumlistener.digest.thread.ThreadSnapshot
import java.io.File
import java.io.IOException

/** The preferences a job reads when it starts. */
data class RunSettings(val maxCostUsd: Double, val voice: String, val voiceB: String, val speed: Double)

/**
 * Runs one claimed job to completion and records the outcome (listener/jobs.py): digests,
 * episodes, section rewrites and script rebuilds, with the same progress, log lines and
 * messages as the server.
 */
class LocalJobRunner(
    private val store: LocalStore,
    private val services: LocalServices,
    private val engine: LocalEngine,
    private val voices: PhoneVoices,
    private val settings: () -> RunSettings,
) {
    fun run(job: JobRow) {
        val ctx = JobContext(job.id, settings().maxCostUsd)
        val started = System.nanoTime()
        val result: MutableMap<String, Any?>
        try {
            ctx.progress("start", 0.0, "Starting", force = true)
            result = when (job.kind) {
                "digest" -> digestJob(job, ctx)
                "audio" -> audioJob(job, ctx)
                "section" -> sectionJob(job, ctx)
                "script" -> scriptJob(job, ctx)
                else -> throw EngineError("Unknown job kind '${job.kind}'.")
            }
        } catch (e: Throwable) {
            if (e is VirtualMachineError && e !is OutOfMemoryError) throw e
            // A stop asked for while Claude calls run in parallel can arrive wrapped in another error.
            if (e is Cancelled || ctx.cancelled()) {
                store.updateJob(job.id) {
                    it.copy(status = "cancelled", message = "Cancelled", finishedAt = iso(), costUsd = pyRound(ctx.reporter.cost.usd, 6))
                }
                ctx.log("Cancelled.", level = "warning")
                return
            }
            val message = friendlyError(e)
            if (!expected(e)) {
                Log.e(TAG, "Job ${job.id} (${job.kind}) failed", e)
                ctx.log(e.stackTraceToString().trim().takeLast(4000), level = "error")
            }
            ctx.log(message, level = "error")
            store.updateJob(job.id) {
                it.copy(status = "failed", message = message, error = message, finishedAt = iso(), costUsd = pyRound(ctx.reporter.cost.usd, 6))
            }
            return
        }
        val seconds = (System.nanoTime() - started) / 1e9
        val summary = (result.remove("message") as? String)?.ifEmpty { null } ?: "Done"
        ctx.log("$summary (${pyFixed(seconds, 0)} s).")
        store.updateJob(job.id) {
            it.copy(
                status = "done", progress = 1.0, stage = "done", message = summary, result = jsonOf(*result.toList().toTypedArray()),
                finishedAt = iso(), costUsd = pyRound(ctx.reporter.cost.usd, 6),
            )
        }
    }

    // --------------------------------------------------------------------- jobs
    private fun digestJob(job: JobRow, ctx: JobContext): MutableMap<String, Any?> {
        val options = engine.options(job.options)
        val snapshotId = job.snapshotId ?: throw NoSuchElementException("snapshot")
        val snapshot = services.loadSnapshot(snapshotId)
        val previous = services.previousSnapshot(snapshot.id)
        val claude = engine.claude()
        ctx.log("Using the ${claude.name} engine on ${snapshot.coverage.captured} captured comments.")
        if (options.makeAudio) ctx.span = 0.0 to 1.0 - AUDIO_SHARE
        val pipeline = engine.pipeline(claude, ctx.reporter)
        val (doc, _) = pipeline.run(snapshot, options, previous)
        val status = statusAfterRun(doc, options)
        val digestId = store.createDigest(
            snapshotId = snapshot.id, threadId = snapshot.post.id, jobId = job.id, title = doc.thread.title,
            options = engine.optionsJson(options), docJson = encodeDoc(doc), engine = claude.name, status = status,
        )
        store.updateJob(job.id) { it.copy(digestId = digestId) }
        val result = linkedMapOf<String, Any?>("digest_id" to digestId, "held" to (status == "review"))
        if (status == "review") {
            val errors = doc.verification?.errors ?: 0
            val reason = if (errors > 0) "$errors sentence(s) failed a check" else "you asked to review every digest"
            ctx.log("Held for review before audio: $reason.", level = "warning")
            result["message"] = "Digest ready for review"
            return result
        }
        if (options.makeAudio) {
            ctx.span = 1.0 - AUDIO_SHARE to 1.0
            result.putAll(renderAudio(digestId, ctx))
            result["message"] = "Digest and episode ready"
        } else {
            result["message"] = "Digest ready"
        }
        return result
    }

    private fun audioJob(job: JobRow, ctx: JobContext): MutableMap<String, Any?> {
        val digestId = job.digestId ?: throw NoSuchElementException("digest")
        return renderAudio(digestId, ctx).apply {
            put("digest_id", digestId)
            put("message", "Episode ready")
        }
    }

    private fun sectionJob(job: JobRow, ctx: JobContext): MutableMap<String, Any?> {
        val sectionId = job.options.strAt("section_id").orEmpty()
        val instruction = job.options.strAt("instruction").orEmpty()
        val d = docContext(job.digestId ?: throw NoSuchElementException("digest"), ctx)
        val before = d.doc.sections.firstOrNull { it.id == sectionId }?.title ?: sectionId
        try {
            d.pipeline.regenerateSection(d.doc, d.analysis, d.snapshot, d.options, sectionId, instruction)
        } catch (e: NoSuchElementException) {
            throw EngineError("That section can't be rewritten (it was added by hand or no longer exists).")
        }
        val version = save(d.digestId, d.version, d.doc, "Rewrote “$before”", ctx)
        return linkedMapOf("digest_id" to d.digestId, "version" to version, "message" to "Section rewritten")
    }

    private fun scriptJob(job: JobRow, ctx: JobContext): MutableMap<String, Any?> {
        val d = docContext(job.digestId ?: throw NoSuchElementException("digest"), ctx)
        d.pipeline.rebuildScript(d.doc, d.analysis, d.snapshot, d.options)
        val version = save(d.digestId, d.version, d.doc, "Rebuilt the listening script", ctx)
        return linkedMapOf("digest_id" to d.digestId, "version" to version, "message" to "Script rebuilt")
    }

    // ------------------------------------------------------------------ helpers
    private class DocContext(
        val digestId: String,
        val version: Int,
        val doc: DigestDoc,
        val snapshot: ThreadSnapshot,
        val options: DigestOptions,
        val pipeline: Pipeline,
        val analysis: Analysis,
    )

    private fun docContext(digestId: String, ctx: JobContext): DocContext {
        val (meta, doc) = services.loadDigest(digestId)
        val snapshot = services.loadSnapshot(doc.snapshotId)
        val options = engine.docOptions(doc)
        val pipeline = engine.pipeline(engine.engineFor(doc), ctx.reporter)
        var analysis = pipeline.loadAnalysis(doc.analysisKey)
        if (analysis == null) {
            ctx.log("The saved analysis of this capture was missing, so the thread is being analyzed again.", level = "warning")
            analysis = pipeline.analyze(snapshot, options)
            doc.analysisKey = pipeline.analysisKey(snapshot, options)
        }
        return DocContext(digestId, meta.version, doc, snapshot, options, pipeline, analysis)
    }

    private fun save(digestId: String, startedVersion: Int, doc: DigestDoc, note: String, ctx: JobContext, status: String? = null): Int {
        val current = store.getDigestRow(digestId)
        if (current != null && current.currentVersion != startedVersion) {
            ctx.log("The digest was edited while this ran; those edits are kept in version ${current.currentVersion} of the history.", level = "warning")
        }
        return services.saveDigest(digestId, doc, editedBy = "pipeline", note = note, status = status)
    }

    /** Records an episode of the digest's current version, rebuilding a stale script first. */
    private fun renderAudio(digestId: String, ctx: JobContext): MutableMap<String, Any?> {
        var (meta, doc) = services.loadDigest(digestId)
        val script = doc.script
        if (script == null || script.stale) {
            ctx.log("The listening script is out of date after edits, so it is rebuilt first.", stage = "script")
            val d = docContext(digestId, ctx)
            d.pipeline.rebuildScript(d.doc, d.analysis, d.snapshot, d.options)
            save(digestId, d.version, d.doc, "Rebuilt the listening script for audio", ctx)
            val reloaded = services.loadDigest(digestId)
            meta = reloaded.first
            doc = reloaded.second
        }
        val episodeId = newId("ep_")
        val outDir = store.episodeDir(episodeId)
        val prefs = settings()
        val available = voices.voices().toSet()
        if (available.isEmpty()) {
            throw SpeechException(
                "This phone has no English text-to-speech voice. In Android's settings, under Text-to-speech output, " +
                    "download an English voice, then try again.",
            )
        }
        val wanted = mapOf("narrator" to prefs.voice, "host_a" to prefs.voice, "host_b" to prefs.voiceB)
        val chosen = wanted.filterValues { it in available }
        val spec = episodeSpec(doc, chosen, prefs.speed)
        ctx.progress("audio", 0.0, "Recording the episode", force = true)
        val result = try {
            renderEpisode(
                spec, outDir, voices,
                progress = { done, total, message ->
                    ctx.check()
                    ctx.progress("audio", if (total > 0) RECORD_SHARE * done / total else 0.0, message)
                },
                cancelled = { ctx.cancelled() },
            )
        } catch (e: Throwable) {
            outDir.deleteRecursively()
            if (e !is Cancelled && ctx.cancelled()) throw Cancelled("Cancelled.")
            throw e
        }
        // The recording is WAV; AAC is about a tenth of the size. If the phone can't encode it, the WAV stays.
        var audioFile = result.audioFile
        var mime = result.mime
        if (audioFile.extension.equals("wav", ignoreCase = true)) {
            ctx.progress("audio", RECORD_SHARE, "Compressing the audio", force = true)
            val m4a = M4aEncoder.encode(audioFile, File(outDir, audioFile.nameWithoutExtension + ".m4a"))
            if (ctx.cancelled()) {
                outDir.deleteRecursively()
                throw Cancelled("Cancelled.")
            }
            if (m4a != null) {
                audioFile.delete()
                audioFile = m4a
                mime = "audio/mp4"
            }
        }
        store.addEpisode(
            EpisodeRow(
                id = episodeId, digestId = digestId, digestVersion = meta.version, title = episodeTitle(doc),
                description = episodeDescription(doc), audioFile = audioFile.name, vttFile = result.vttFile?.name,
                chaptersFile = result.chaptersFile?.name, durationS = result.durationS, sizeBytes = audioFile.length(),
                mime = mime, engine = result.engine, voices = result.voices, loudnessLufs = result.loudnessLufs,
                createdAt = iso(),
            ),
            timingsJson(result),
        )
        val minutes = result.durationS / 60
        ctx.log(
            "Recorded ${pyFixed(minutes, 1)} minutes with ${result.engine} (${result.cacheHits} sentences reused, " +
                "${result.cacheMisses} synthesized).",
            stage = "audio",
        )
        return linkedMapOf("episode_id" to episodeId, "duration_s" to result.durationS)
    }

    // ----------------------------------------------------------------- context
    /** Progress, log lines, cost records and cancellation for one running job (jobs.JobContext). */
    private inner class JobContext(val jobId: String, maxCostUsd: Double?) {
        @Volatile var span: Pair<Double, Double> = 0.0 to 1.0
        private val lock = Any()
        private var lastWrite = 0L
        private var lastStage: String? = null
        private var checkedAt = 0L
        @Volatile private var cancelledFlag = false

        val reporter = Reporter(
            progress = { stage, overall, message -> progress(stage, overall, message) },
            log = { level, message, stage -> log(message, level, stage) },
            record = { _, usage, cached -> record(usage, cached) },
            maxCostUsd = maxCostUsd,
            cancelled = { cancelled() },
        )

        /** Cancelling is a status the app sets; checked at most twice a second. */
        fun cancelled(): Boolean {
            if (cancelledFlag) return true
            val now = System.nanoTime()
            val due = synchronized(lock) {
                (now - checkedAt >= CANCEL_POLL_NS).also { if (it) checkedAt = now }
            }
            if (due) cancelledFlag = store.getJob(jobId)?.status == "cancelling"
            return cancelledFlag
        }

        fun check() {
            if (cancelled()) throw Cancelled("Cancelled.")
        }

        /** Progress within the current span of the job's progress bar. */
        fun progress(stage: String, fraction: Double, message: String, force: Boolean = false) {
            val (lo, hi) = span
            val overall = lo + (hi - lo) * fraction.coerceIn(0.0, 1.0)
            val now = System.nanoTime()
            val newStage: Boolean
            synchronized(lock) {
                newStage = stage != lastStage
                if (!(force || newStage) && now - lastWrite < PROGRESS_EVERY_NS) return
                lastWrite = now
                lastStage = stage
            }
            if (newStage && message.isNotEmpty()) log(message, stage = stage)
            store.updateJob(jobId, persist = newStage || force) {
                it.copy(stage = stage, progress = pyRound(overall, 4), message = message, costUsd = pyRound(reporter.cost.usd, 6))
            }
        }

        fun log(message: String, level: String = "info", stage: String? = null) {
            store.addJobLog(jobId, message, level = level, stage = stage, persist = level != "info")
        }

        private fun record(usage: Usage, cached: Boolean) {
            if (cached) return // cache hits count in the digest's cost info, not as calls
            store.addCost(usage.inputTokens.toLong(), usage.outputTokens.toLong(), usage.costUsd)
        }
    }

    companion object {
        private const val TAG = "LocalJobs"
        /** The share of a digest job's progress bar for recording the episode. */
        const val AUDIO_SHARE = 0.2
        /** The share of the audio stage for synthesizing speech; compressing it takes the rest. */
        private const val RECORD_SHARE = 0.95
        private const val PROGRESS_EVERY_NS = 400_000_000L
        private const val CANCEL_POLL_NS = 500_000_000L

        /** "review" when the review gate holds the digest (errors, or always review), else "ready". */
        fun statusAfterRun(doc: DigestDoc, options: DigestOptions): String {
            val held = options.reviewGate == "always_review" || doc.verification?.holdAudio == true
            return if (held) "review" else "ready"
        }

        private fun expected(e: Throwable) = e is EngineError || e is IllegalArgumentException || e is NoSuchElementException ||
            e is IOException || e is SpeechException

        /** The message the job page shows (jobs.friendly_error). */
        fun friendlyError(e: Throwable): String = when {
            e is BudgetExceeded -> e.message.orEmpty()
            e is NoSuchElementException -> "Something this job needed was deleted (a capture, digest or section)."
            e is OutOfMemoryError -> "This phone ran out of memory making the digest. Try a shorter digest or fewer comments."
            expected(e) -> e.message?.trim()?.ifEmpty { null } ?: e.javaClass.simpleName
            else -> "Unexpected error (${e.javaClass.simpleName}: ${e.message}). The job log has the details."
        }

        // ------------------------------------------------- episode text (episode.py)
        fun episodeTitle(doc: DigestDoc): String = pyStrip(doc.thread.title).ifEmpty { "r/${doc.thread.subreddit} discussion" }

        fun episodeDescription(doc: DigestDoc): String {
            val kind = if (doc.engine == "heuristic") "An automatic" else "An AI-generated"
            val parts = mutableListOf("$kind digest of a discussion on r/${doc.thread.subreddit}.", doc.coverageNote)
            if (doc.tldr.isNotEmpty()) parts += doc.tldr.joinToString(" ") { renderText(it, doc, "plain") }
            parts += "Original thread: ${doc.thread.url}"
            return parts.filter { it.isNotEmpty() }.joinToString(" ")
        }

        /** The script with its placeholders rendered: plain text for the transcript, speech for the voices. */
        fun episodeSpec(doc: DigestDoc, voices: Map<String, String> = emptyMap(), speed: Double = 1.0, chime: Boolean = true): EpisodeSpec {
            val script = doc.script ?: throw IllegalArgumentException("This digest has no listening script yet.")
            val state = SpeechState() // one state for the whole episode, so "a commenter mentioned earlier" works
            val chapters = script.chapters.mapNotNull { chapter ->
                val segments = chapter.segments.mapNotNull { segment ->
                    val sentences = segment.sentences.map { s ->
                        SpokenSentence(id = s.id, text = renderText(s, doc, "plain"), speak = renderText(s, doc, "speech", state))
                    }
                    if (sentences.isEmpty()) null else SpokenSegment(id = segment.id, speaker = segment.speaker, sentences = sentences)
                }
                if (segments.isEmpty()) null else SpokenChapter(id = chapter.id, title = chapter.title, segments = segments)
            }
            return EpisodeSpec(
                title = episodeTitle(doc), description = episodeDescription(doc), chapters = chapters,
                voices = voices, speed = speed, chime = chime, comment = doc.thread.url,
            )
        }
    }
}
